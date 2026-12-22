<?php

declare(strict_types=1);

use App\Jobs\FanOutMessage;
use App\Jobs\SendPushNotification;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;

function archiveSet(string $token, int $cid, bool $archived): void
{
    test()->withToken($token)
        ->putJson("/api/v1/conversations/{$cid}/archived", ['archived' => $archived])
        ->assertNoContent();
}

function archiveAtOf(int $cid, int $userId): ?string
{
    return DB::table('participants')
        ->where(['conversation_id' => $cid, 'user_id' => $userId])
        ->value('archived_at');
}

it('archives a conversation that holds no messages', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'cid' => $cid] = pair();

    archiveSet($ravi, $cid, true);

    expect(archiveAtOf($cid, $me))->not->toBeNull()
        ->and(DB::table('messages')->where('conversation_id', $cid)->count())->toBe(0);
});

it('writes the request instant, re-archives with a new one, and clears to NULL', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $me, 'cid' => $cid] = pair();

    send($asha, $cid, 'the reason I am archiving this')->assertCreated();

    archiveSet($ravi, $cid, true);

    // The marker is the moment of archiving, rounded once into its millisecond column, and
    // nothing else.
    $isNow = fn () => (bool) DB::scalar(
        'SELECT archived_at = CAST(now() AS timestamptz(3)) FROM participants WHERE conversation_id = ? AND user_id = ?',
        [$cid, $me],
    );

    expect($isNow())->toBeTrue();

    // Re-archiving is the same single write again: a fresh stamp.
    DB::update(
        "UPDATE participants SET archived_at = archived_at - interval '1 minute' WHERE conversation_id = ? AND user_id = ?",
        [$cid, $me],
    );

    archiveSet($ravi, $cid, true);

    expect($isNow())->toBeTrue();

    // Clearing is NULL and never a sentinel.
    archiveSet($ravi, $cid, false);

    expect(archiveAtOf($cid, $me))->toBeNull();
});

it('leaves a message, an edit, a delete and a reaction unable to touch the marker', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $me, 'cid' => $cid] = pair();

    $messageId = (int) send($asha, $cid, 'newest')->assertCreated()->json('d.message_id');

    archiveSet($ravi, $cid, true);
    $written = archiveAtOf($cid, $me);

    send($asha, $cid, 'a later message')->assertCreated();
    test()->withToken($asha)->patchJson("/api/v1/messages/{$messageId}", ['body' => 'edited'])->assertOk();
    react($ravi, $messageId, "\u{1F44D}")->assertOk();
    test()->withToken($asha)->deleteJson("/api/v1/messages/{$messageId}")->assertOk();

    expect(archiveAtOf($cid, $me))->toBe($written);
});

it('archives a pinned conversation without clearing the pin and without touching unread', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $me, 'cid' => $cid] = pair();

    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/pinned", ['pinned' => true])
        ->assertNoContent();

    send($asha, $cid, 'one')->assertCreated();
    send($asha, $cid, 'two')->assertCreated();

    $unreadBefore = (int) conversationIn(delta($ravi), $cid)['unread_count'];
    expect($unreadBefore)->toBe(2);

    archiveSet($ravi, $cid, true);

    $row = DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $me])->first();

    expect($row->archived_at)->not->toBeNull()
        // Archive outranks pin; it does not clear it, so un-archiving restores the
        // conversation to the pinned group with no second action.
        ->and((bool) $row->pinned)->toBeTrue()
        ->and($row->muted_until)->toBeNull()
        ->and((int) conversationIn(delta($ravi), $cid)['unread_count'])->toBe($unreadBefore);
});

it('keeps archiving private to the archiving participant', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $her, 'cid' => $cid] = pair();

    $hersBefore = array_column(delta($asha)['conversations'], 'id');

    archiveSet($ravi, $cid, true);

    expect(archiveAtOf($cid, $her))->toBeNull()
        // Her chat list is byte-identical in composition and order.
        ->and(array_column(delta($asha)['conversations'], 'id'))->toBe($hersBefore);
});

it('delivers and fans out exactly as before, and silences only the badge', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $me, 'cid' => $cid] = pair();

    for ($i = 1; $i <= 4; $i++) {
        send($asha, $cid, "unread {$i}")->assertCreated();
    }

    expect((int) delta($ravi)['badge'])->toBe(4);

    archiveSet($ravi, $cid, true);

    Queue::fake([FanOutMessage::class, SendPushNotification::class]);

    send($asha, $cid, 'a fifth, into an archived conversation')->assertCreated();

    // Delivery is untouched: the message fans out exactly as into any other conversation.
    // Whether it alerts is the client's decision (it posts nothing for an archived chat unless
    // mentioned), because the wake also serves convergence.
    Queue::assertPushed(FanOutMessage::class, 1);

    $after = delta($ravi);

    expect((int) $after['badge'])->toBe(0)
        ->and((int) conversationIn($after, $cid)['unread_count'])->toBe(5)
        ->and(DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $me])
            ->value('muted_until'))->toBeNull();
});

it('stores archived_at on a millisecond boundary', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'cid' => $cid] = pair();

    // The column keeps its declared precision. Nothing compares it with `last_message_at` any
    // more, but every timestamp on the wire is millisecond Zulu, and a stored value finer than
    // that would round differently on the way out.
    expect((int) DB::scalar(<<<'SQL'
        SELECT datetime_precision FROM information_schema.columns
         WHERE table_name = 'participants' AND column_name = 'archived_at'
    SQL))->toBe(3);

    archiveSet($ravi, $cid, true);

    expect((int) DB::scalar(<<<'SQL'
        SELECT EXTRACT(MICROSECONDS FROM archived_at)::bigint % 1000
          FROM participants WHERE conversation_id = ? AND user_id = ?
    SQL, [$cid, $me]))->toBe(0);
});
