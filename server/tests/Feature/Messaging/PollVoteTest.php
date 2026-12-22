<?php

declare(strict_types=1);

use App\Jobs\FanOutPoll;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;
use Illuminate\Testing\TestResponse;

/*
 * Polls: voting, retracting, and closing
 *
 * Two claims carry this file.
 *
 * A vote is not an edit. It allocates a `rev` and touches nothing else on the message -- not
 * `body`, not `edited_at`, not `seq` -- and it does not touch the chat list at all.
 */

/**
 * Everything a vote could write if the "not an edit, not a chat-list touch" rule were broken,
 * in one value.
 *
 * `updated_at` is deliberately EXCLUDED and `last_rev` deliberately included: a vote must move
 * both, because they are the delta cursor -- without them no device would learn the tally
 * changed. What it must not move is everything else here.
 *
 * @return array<string, mixed>
 */
function voteState(int $conversationId, int $messageId): array
{
    $message = DB::selectOne('SELECT body, seq, edited_at, deleted_at FROM messages WHERE id = ?', [$messageId]);
    $conversation = DB::selectOne(
        'SELECT last_seq, last_message_at, last_message_preview, last_message_sender_id FROM conversations WHERE id = ?',
        [$conversationId],
    );

    return [
        'body' => $message->body,
        'seq' => (int) $message->seq,
        'edited_at' => $message->edited_at,
        'deleted_at' => $message->deleted_at,
        'last_seq' => (int) $conversation->last_seq,
        'last_message_at' => $conversation->last_message_at,
        'last_message_preview' => $conversation->last_message_preview,
        'last_message_sender_id' => $conversation->last_message_sender_id,
    ];
}

/** @param  list<int>  $options */
function vote(string $token, int $messageId, array $options): TestResponse
{
    return test()->withToken($token)->putJson("/api/v1/messages/{$messageId}/vote", ['options' => $options]);
}

function closePoll(string $token, int $messageId): TestResponse
{
    return test()->withToken($token)->postJson("/api/v1/messages/{$messageId}/poll/close");
}

function voteRows(int $messageId, int $userId): array
{
    return array_map(
        static fn (object $row) => (int) $row->option_idx,
        DB::select(
            'SELECT option_idx FROM poll_votes WHERE message_id = ? AND user_id = ? ORDER BY option_idx',
            [$messageId, $userId],
        ),
    );
}

it('records a vote and returns the whole tally', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Chai or coffee?')->json('d.message_id');

    $response = vote($asha, $id, [1]);

    $response->assertOk()
        ->assertJsonPath('d.poll.options.0.voters', [])
        ->assertJsonPath('d.poll.options.1.voters', [(string) $ashaId]);

    expect(voteRows($id, $ashaId))->toBe([1]);
});

it('replaces the previous choice in a single-choice poll', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Chai or coffee?')->json('d.message_id');

    vote($asha, $id, [0])->assertOk();
    vote($asha, $id, [1])->assertOk();

    // One row, not two: changing a vote is a delete-and-insert, not an append.
    expect(voteRows($id, $ashaId))->toBe([1]);
});

it('refuses two indices on a single-choice poll rather than truncating', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Chai or coffee?')->json('d.message_id');
    vote($asha, $id, [0])->assertOk();

    // The client has a bug; quietly picking one of the two would hide it while recording a
    // vote the user did not cast. The refusal is validation, not conflict — nothing about the
    // poll's state is wrong, only the request — and the voter's EXISTING row survives
    // untouched.
    vote($asha, $id, [0, 1])->assertStatus(422);

    expect(voteRows($id, $ashaId))->toBe([0]);
});

it('holds several options at once in a multi-select poll', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Which?', ['A', 'B', 'C'], ['multi' => true])->json('d.message_id');

    vote($asha, $id, [0, 2])->assertOk();

    expect(voteRows($id, $ashaId))->toBe([0, 2]);
});

it('retracts a vote entirely when given an empty option set', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Chai or coffee?')->json('d.message_id');

    vote($asha, $id, [0])->assertOk();
    vote($asha, $id, [])->assertOk()->assertJsonPath('d.poll.options.0.voters', []);

    expect(voteRows($id, $ashaId))->toBe([]);
});

it('counts each participant once and shows both voters', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Chai or coffee?')->json('d.message_id');

    vote($ravi, $id, [0])->assertOk();
    $response = vote($asha, $id, [0])->assertOk();

    // Both ids, and the payload is the same for every reader -- "did I vote" is derived
    // client-side from this list, never carried as a field.
    expect($response->json('d.poll.options.0.voters'))
        ->toEqualCanonicalizing([(string) $raviId, (string) $ashaId]);
});

it('writes nothing to the message or the chat list, and moves only the rev', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Chai or coffee?')->json('d.message_id');

    $before = voteState($cid, $id);
    $revBefore = (int) DB::scalar('SELECT rev FROM messages WHERE id = ?', [$id]);

    vote($asha, $id, [0])->assertOk();

    expect(voteState($cid, $id))->toBe($before)
        ->and((int) DB::scalar('SELECT rev FROM messages WHERE id = ?', [$id]))->toBeGreaterThan($revBefore);
});

it('allocates no rev when the same vote is submitted twice', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Chai or coffee?')->json('d.message_id');

    vote($asha, $id, [1])->assertOk();

    $rev = (int) DB::scalar('SELECT rev FROM messages WHERE id = ?', [$id]);
    $lastRev = (int) DB::scalar('SELECT last_rev FROM conversations WHERE id = ?', [$cid]);

    // The replay an at-least-once outbox makes routine.
    vote($asha, $id, [1])->assertOk();

    expect((int) DB::scalar('SELECT rev FROM messages WHERE id = ?', [$id]))->toBe($rev)
        ->and((int) DB::scalar('SELECT last_rev FROM conversations WHERE id = ?', [$cid]))->toBe($lastRev);
});

it('treats a differently ordered resubmission as the same vote', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Which?', ['A', 'B', 'C'], ['multi' => true])->json('d.message_id');

    vote($asha, $id, [0, 2])->assertOk();
    $rev = (int) DB::scalar('SELECT rev FROM messages WHERE id = ?', [$id]);

    // Two devices can submit the same set in either order; without a canonical ordering one of
    // them would allocate a rev for no change.
    vote($asha, $id, [2, 0])->assertOk();

    expect((int) DB::scalar('SELECT rev FROM messages WHERE id = ?', [$id]))->toBe($rev);
});

it('dispatches one fan-out per real vote and none for a replay', function () {
    Queue::fake();

    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Chai or coffee?')->json('d.message_id');

    vote($asha, $id, [0])->assertOk();
    Queue::assertPushed(FanOutPoll::class, 1);

    vote($asha, $id, [0])->assertOk();
    Queue::assertPushed(FanOutPoll::class, 1);
});

/* Refusals. */

it('refuses an out-of-range option', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Chai or coffee?')->json('d.message_id');

    vote($asha, $id, [7])
        ->assertStatus(422)
        ->assertJsonPath('error.fields', ['options' => ['out_of_range']]);

    expect((int) DB::scalar('SELECT count(*) FROM poll_votes'))->toBe(0);
});

it('refuses a vote from someone outside the conversation', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();
    ['token' => $stranger] = signIn('stranger@example.com', 'stranger');

    $id = (int) pollSend($ravi, $cid, 'Chai or coffee?')->json('d.message_id');

    vote($stranger, $id, [0])->assertNotFound();

    expect((int) DB::scalar('SELECT count(*) FROM poll_votes'))->toBe(0);
});

it('refuses a vote on a message that is not a poll', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'just text')->json('d.message_id');

    vote($asha, $id, [0])->assertNotFound();
});

it('closes a poll, and the close refuses the next vote with poll_closed', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Chai or coffee?')->json('d.message_id');

    vote($asha, $id, [0])->assertOk();

    closePoll($ravi, $id)->assertOk()->assertJsonPath('d.poll.closed_at', fn ($v) => $v !== null);

    vote($asha, $id, [1])
        ->assertStatus(409)
        ->assertJsonPath('error.code', 'poll_closed');

    // The vote cast before the close survives it.
    expect(voteRows($id, (int) DB::scalar('SELECT id FROM users WHERE username = ?', ['asha'])))->toBe([0]);
});

it('refuses a close from anyone but the author', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Chai or coffee?')->json('d.message_id');

    closePoll($asha, $id)->assertNotFound();

    expect(DB::scalar('SELECT closed_at FROM polls WHERE message_id = ?', [$id]))->toBeNull();
});

it('answers a repeat close idempotently and allocates no second rev', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Chai or coffee?')->json('d.message_id');

    closePoll($ravi, $id)->assertOk();

    $rev = (int) DB::scalar('SELECT rev FROM messages WHERE id = ?', [$id]);
    $closedAt = DB::scalar('SELECT closed_at FROM polls WHERE message_id = ?', [$id]);

    closePoll($ravi, $id)->assertOk();

    // Neither the rev nor the timestamp moves: closing is a one-way door held by a WHERE
    // clause, so the second call has nothing to do.
    expect((int) DB::scalar('SELECT rev FROM messages WHERE id = ?', [$id]))->toBe($rev)
        ->and(DB::scalar('SELECT closed_at FROM polls WHERE message_id = ?', [$id]))->toBe($closedAt);
});

it('refuses a vote on a deleted poll', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Chai or coffee?')->json('d.message_id');

    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    vote($asha, $id, [0])->assertNotFound();
});
