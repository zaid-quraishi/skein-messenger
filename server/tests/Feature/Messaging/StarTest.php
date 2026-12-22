<?php

declare(strict_types=1);

use App\Jobs\FanOutMessage;
use App\Jobs\FanOutReaction;
use App\Jobs\SendPushNotification;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;

/*
 * Stars: the two operations, and the rule that they write nothing
 *
 * Two claims are load-bearing here and both are asserted mechanically rather than trusted.
 *
 * Idempotency is the primary key, not this suite's good behaviour and not a rule the client has
 * to know: `ON CONFLICT (message_id, user_id) DO NOTHING` and a zero-row `DELETE` mean a retry
 * after an uncertain response is safe by construction. An at-least-once outbox makes that
 * replay the EXPECTED case.
 */

/**
 * Everything a star could possibly write if the rule were broken, in one value.
 *
 * The message's own `rev`; the conversation's `last_rev` and `last_seq`; and all three
 * chat-list denormalisation fields, which are the columns `ReactMessage`'s allocation is
 * deliberately narrower than -- so a star that grew a `last_message_preview` write would show
 * here even though nothing else in the system reads one from a star.
 *
 * @return array<string, mixed>
 */
function starState(int $conversationId, int $messageId): array
{
    return [
        'message' => (array) DB::table('messages')
            ->where('id', $messageId)
            ->select('rev', 'seq', 'body', 'edited_at', 'deleted_at')
            ->first(),
        'conversation' => (array) DB::table('conversations')
            ->where('id', $conversationId)
            ->select('last_rev', 'last_seq', 'updated_at',
                'last_message_at', 'last_message_preview', 'last_message_sender_id')
            ->first(),
        'participants' => DB::table('participants')
            ->where('conversation_id', $conversationId)
            ->orderBy('user_id')
            ->get()
            ->map(fn ($row) => (array) $row)
            ->all(),
    ];
}

function starRows(int $messageId): int
{
    return DB::table('message_stars')->where('message_id', $messageId)->count();
}

it('leaves exactly one row when a message is starred twice, and neither call errors', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'the address is 14 Juhu Lane')->json('d.message_id');

    star($ravi, $id)->assertNoContent();
    star($ravi, $id)->assertNoContent();

    expect(starRows($id))->toBe(1);
});

it('succeeds twice when a message is unstarred twice, and leaves none', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');

    star($ravi, $id)->assertNoContent();

    unstar($ravi, $id)->assertNoContent();
    unstar($ravi, $id)->assertNoContent();

    expect(starRows($id))->toBe(0);
});

it('succeeds unstarring a message that was never starred', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');

    unstar($ravi, $id)->assertNoContent();

    expect(starRows($id))->toBe(0);
});

/*
 * THE RULE. A star writes nothing to the message, nothing to the conversation, and dispatches
 * nothing.
 *
 * The queue fake is FULL -- `Queue::fake()` with no argument -- so the claim is "nothing
 * whatever was dispatched", which survives a future job added to this path, rather than "not
 * these three", which would not.
 */
it('writes nothing to the message, the conversation or the queue', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'meet at seven')->json('d.message_id');

    $before = starState($cid, $id);

    Queue::fake();

    star($ravi, $id)->assertNoContent();
    star($asha, $id)->assertNoContent();
    unstar($asha, $id)->assertNoContent();

    expect(starState($cid, $id))->toEqual($before);

    Queue::assertNothingPushed();
    Queue::assertNotPushed(FanOutMessage::class);
    Queue::assertNotPushed(FanOutReaction::class);
    Queue::assertNotPushed(SendPushNotification::class);
});

/*
 * A non-participant and a nonexistent id reach ONE 404 -- the same status, the same body, byte
 * for byte. Compared as raw content rather than as decoded fields, because a distinguishing
 * key added later would have to survive an exact string comparison to pass.
 */
it('answers a non-participant and an unknown id with byte-identical 404s', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();
    ['token' => $stranger] = signIn('kiran@example.com', 'kiran_p');

    $id = (int) send($ravi, $cid, 'private')->json('d.message_id');

    $foreign = star($stranger, $id)->assertNotFound();
    $missing = star($stranger, $id + 9_999_999)->assertNotFound();

    expect($foreign->getContent())->toBe($missing->getContent());
    expect($foreign->getStatusCode())->toBe($missing->getStatusCode());

    expect(starRows($id))->toBe(0);
});

it('refuses a star on a tombstone with the same 404', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'oops')->json('d.message_id');

    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    star($ravi, $id)->assertNotFound();

    expect(starRows($id))->toBe(0);
});

/*
 * Two users, two independent facts. This is the whole of "a star is per user and per message":
 * the primary key's second column is what makes it true, and neither row can be reached
 * through the other.
 */
it('keeps two users stars independent, and removing one leaves the other', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'both of us want this')->json('d.message_id');

    star($ravi, $id)->assertNoContent();
    star($asha, $id)->assertNoContent();

    expect(starRows($id))->toBe(2);

    unstar($ravi, $id)->assertNoContent();

    expect(DB::table('message_stars')->where('message_id', $id)->pluck('user_id')->all())
        ->toEqual([$ashaId]);

    // And the removal did not reach the other user's list.
    expect(starredIds($asha))->toBe([$id]);
    expect(starredIds($ravi))->toBe([]);

    expect($raviId)->not->toBe($ashaId);
});

/*
 * The delete-side rule. Every star on the message goes with the body, inside the tombstone
 * transaction.
 *
 * "Inside the transaction" is asserted the only way it is observable from outside one: the rows
 * are gone the instant the delete's response is written, and the whole removal cost exactly one
 * revision -- the delete's own -- rather than one per star. A removal that ran afterwards, or
 * that allocated its own, would fail one of those two.
 */
it('removes every star on a deleted message and allocates one rev for all of them', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'delete me')->json('d.message_id');

    star($ravi, $id)->assertNoContent();
    star($asha, $id)->assertNoContent();

    expect(starRows($id))->toBe(2);

    $revBefore = (int) DB::table('conversations')->where('id', $cid)->value('last_rev');

    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    expect(starRows($id))->toBe(0);
    expect((int) DB::table('conversations')->where('id', $cid)->value('last_rev'))
        ->toBe($revBefore + 1);

    expect(starredIds($ravi))->toBe([]);
    expect(starredIds($asha))->toBe([]);
});

/*
 * The counterpart, and the reason the statement takes no branch: deleting an unstarred message
 * is observably unchanged. Two deletes are compared against each other rather than against
 * remembered numbers -- one message that was starred and one that never was -- so "unchanged"
 * means "the same delete".
 */
it('leaves the delete of an unstarred message observably unchanged', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $starred = (int) send($ravi, $cid, 'one')->json('d.message_id');
    $plain = (int) send($ravi, $cid, 'two')->json('d.message_id');

    star($ravi, $starred)->assertNoContent();

    $before = (int) DB::table('conversations')->where('id', $cid)->value('last_rev');

    $withStars = test()->withToken($ravi)->deleteJson("/api/v1/messages/{$starred}")->assertOk()->json();
    $mid = (int) DB::table('conversations')->where('id', $cid)->value('last_rev');

    $without = test()->withToken($ravi)->deleteJson("/api/v1/messages/{$plain}")->assertOk()->json();
    $after = (int) DB::table('conversations')->where('id', $cid)->value('last_rev');

    // One rev each, and the same body shape from both.
    expect($mid - $before)->toBe(1);
    expect($after - $mid)->toBe(1);
    expect(array_keys($without['d']))->toBe(array_keys($withStars['d']));
    expect($without['t'])->toBe($withStars['t']);

    // And a repeat delete of the once-starred message still short-circuits.
    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$starred}")->assertOk();

    expect((int) DB::table('conversations')->where('id', $cid)->value('last_rev'))->toBe($after);
});
