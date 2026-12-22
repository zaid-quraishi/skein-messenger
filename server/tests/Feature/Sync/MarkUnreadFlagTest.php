<?php

declare(strict_types=1);

use App\Events\ConversationChanged;
use App\Events\DeliveredUpdated;
use App\Events\ReadUpdated;
use App\Events\TicksUpdated;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;

function mufRow(int $cid, int $userId): object
{
    return DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $userId])->first();
}

function mufUnread(string $token, int $cid, array $body = []): void
{
    test()->withToken($token)->postJson("/api/v1/conversations/{$cid}/unread", $body)->assertNoContent();
}

function mufRead(string $token, int $cid, int $seq): void
{
    test()->withToken($token)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => $seq]])->assertNoContent();
}

/** @return list<list<int>> the audience of every conv.changed dispatched so far */
function mufChanged(): array
{
    return Event::dispatched(ConversationChanged::class)->map(fn (array $args) => $args[0]->userIds)->values()->all();
}

it('sets the flag and moves no watermark, tells the actor, and tells no peer anything', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    foreach (range(1, 10) as $i) {
        send($ravi, $cid, "m{$i}")->assertCreated();
    }

    mufRead($asha, $cid, 10);

    $before = mufRow($cid, $ashaId);
    $peerBefore = mufRow($cid, $raviId);

    Event::fake([ConversationChanged::class, ReadUpdated::class, DeliveredUpdated::class, TicksUpdated::class]);

    // `from_seq` is still accepted and ignored, as is anything else in the body.
    mufUnread($asha, $cid, ['d' => ['from_seq' => 6]]);

    $after = mufRow($cid, $ashaId);

    expect((bool) $after->marked_unread)->toBeTrue()
        ->and((int) $after->last_read_seq)->toBe(10)
        ->and($after->last_read_at)->toBe($before->last_read_at)
        ->and((int) $after->last_delivered_seq)->toBe((int) $before->last_delivered_seq)
        // The peer's row is untouched, byte for byte.
        ->and(mufRow($cid, $raviId))->toEqual($peerBefore);

    Event::assertNotDispatched(ReadUpdated::class);
    Event::assertNotDispatched(DeliveredUpdated::class);
    Event::assertNotDispatched(TicksUpdated::class);
    expect(mufChanged())->toBe([[$ashaId]]);

    // The peer's delta shows no trace of it: its own row says false.
    expect(conversationIn(delta($ravi), $cid)['marked_unread'])->toBeFalse()
        ->and(conversationIn(delta($asha), $cid)['marked_unread'])->toBeTrue();
});

it('ignores whatever body it is sent', function () {
    ['asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    test()->withToken($asha)->postJson("/api/v1/conversations/{$cid}/unread", ['d' => ['from_seq' => 'not a number']])
        ->assertNoContent();
    test()->withToken($asha)->postJson("/api/v1/conversations/{$cid}/unread")->assertNoContent();

    expect((bool) mufRow($cid, $ashaId)->marked_unread)->toBeTrue();
});

it('sends nothing when the conversation is already marked', function () {
    ['asha' => $asha, 'cid' => $cid] = pair();

    mufUnread($asha, $cid);

    Event::fake([ConversationChanged::class, ReadUpdated::class]);

    mufUnread($asha, $cid);

    Event::assertNotDispatched(ConversationChanged::class);
    Event::assertNotDispatched(ReadUpdated::class);
});

it('clears the flag on a read whose seq changes nothing, and says so to the actor alone', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    foreach (range(1, 3) as $i) {
        send($ravi, $cid, "m{$i}")->assertCreated();
    }

    mufRead($asha, $cid, 3);
    mufUnread($asha, $cid);

    $before = mufRow($cid, $ashaId);

    Event::fake([ConversationChanged::class, ReadUpdated::class]);

    // Opening a chat that was already read: the seq is the watermark itself.
    mufRead($asha, $cid, 3);

    $after = mufRow($cid, $ashaId);

    expect((bool) $after->marked_unread)->toBeFalse()
        ->and((int) $after->last_read_seq)->toBe(3)
        ->and($after->last_read_at)->toBe($before->last_read_at);

    // A no-op seq still sends no read.update; the flag's own frame goes to her.
    Event::assertNotDispatched(ReadUpdated::class);
    expect(mufChanged())->toBe([[$ashaId]]);

    // And a second no-op read, with nothing left to clear, sends nothing.
    mufRead($asha, $cid, 3);
    expect(mufChanged())->toBe([[$ashaId]]);
});

it('clears the flag in the same statement as a real advance', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    foreach (range(1, 5) as $i) {
        send($ravi, $cid, "m{$i}")->assertCreated();
    }

    mufUnread($asha, $cid);

    Event::fake([ConversationChanged::class, ReadUpdated::class]);

    mufRead($asha, $cid, 5);

    expect((bool) mufRow($cid, $ashaId)->marked_unread)->toBeFalse()
        ->and((int) mufRow($cid, $ashaId)->last_read_seq)->toBe(5);

    Event::assertDispatched(ReadUpdated::class);
    expect(mufChanged())->toBe([[$ashaId]]);
});

it('clears the flag in a group read too, which returns before the DM branch', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    $ashaId = (int) $ashaUser->id;

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $seq = (int) DB::table('conversations')->where('id', $cid)->value('last_seq');

    mufRead($asha, $cid, $seq);
    mufUnread($asha, $cid);

    Event::fake([ConversationChanged::class]);

    mufRead($asha, $cid, $seq);

    expect((bool) mufRow($cid, $ashaId)->marked_unread)->toBeFalse()
        ->and(mufChanged())->toBe([[$ashaId]]);
});

it('clears the flag when the user sends, without a separate frame', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    send($ravi, $cid, 'hello')->assertCreated();
    mufUnread($asha, $cid);

    Event::fake([ConversationChanged::class]);

    send($asha, $cid, 'replying is reading')->assertCreated();

    expect((bool) mufRow($cid, $ashaId)->marked_unread)->toBeFalse();

    // The message itself reaches every one of her devices, and each clears the mark on seeing
    // her own message, so no conv.changed is spent on it.
    Event::assertNotDispatched(ConversationChanged::class);
});

it('carries marked_unread on every delta row, present and boolean, false by default', function () {
    ['asha' => $asha, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $payload = delta($asha);

    expect($payload['conversations'])->not->toBeEmpty();

    foreach ($payload['conversations'] as $row) {
        expect($row)->toHaveKey('marked_unread')
            ->and($row['marked_unread'])->toBeFalse();
    }

    mufUnread($asha, $cid);

    expect(conversationIn(delta($asha), $cid)['marked_unread'])->toBeTrue();

    // The find-or-create response carries it too.
    expect(test()->withToken($asha)->postJson('/api/v1/conversations', ['peer_user_id' => $raviId])
        ->assertOk()->json('conversation.marked_unread'))->toBeTrue();
});
