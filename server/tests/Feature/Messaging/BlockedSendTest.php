<?php

declare(strict_types=1);

use App\Support\ErrorCode;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

/**
 * Everything a send could possibly have allocated or denormalised, in one value. Snapshot,
 * refuse, snapshot, compare -- rather than remembering which columns a refusal might have
 * touched, which is the shape `groupState()` already established for membership.
 *
 * @return array<string, mixed>
 */
function blockedState(int $conversationId): array
{
    return [
        'conversation' => (array) DB::table('conversations')
            ->where('id', $conversationId)
            ->select('last_seq', 'last_rev', 'last_message_at', 'last_message_preview', 'last_message_sender_id')
            ->first(),
        'seqs' => DB::table('messages')->where('conversation_id', $conversationId)
            ->orderBy('seq')->pluck('seq')->map(fn ($s) => (int) $s)->all(),
        'messages' => DB::table('messages')->where('conversation_id', $conversationId)
            ->orderBy('seq')->get(['id', 'seq', 'rev', 'body', 'sender_id', 'created_at'])
            ->map(fn ($row) => (array) $row)->all(),
    ];
}

/** The `seq` values one participant can actually read, from `/sync`. */
function blockedReadableSeqs(string $token, int $conversationId): array
{
    $batch = batchFor(sync($token, [$conversationId => 0]), $conversationId);

    return collect($batch['messages'] ?? [])->pluck('seq')->map(fn ($s) => (int) $s)->sort()->values()->all();
}

/**
 * The three refusals, from ONE sender, in one call -- so the comparison below cannot
 * accidentally be between two different senders' answers.
 *
 * @return array{blocked: array, foreign: array, nothing: array}
 */
function blockedThreeRefusals(string $token, int $blockedCid, int $foreignCid): array
{
    $refuse = function (int $cid) use ($token): array {
        $response = send($token, $cid, 'hello');

        $response->assertNotFound();

        return ['status' => $response->getStatusCode(), 'body' => $response->json()];
    };

    return [
        'blocked' => $refuse($blockedCid),
        'foreign' => $refuse($foreignCid),
        'nothing' => $refuse(999_999),
    ];
}

it('refuses a blocked send byte-identically to a foreign and a nonexistent conversation', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'asha' => $asha, 'asha_id' => $her, 'cid' => $cid] = pair();

    // A conversation Asha is not a participant of, and does not know exists.
    ['user' => $strangerUser] = signIn('stranger@example.com', 'stranger');
    $foreign = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $strangerUser->id])
        ->assertOk()->json('conversation.id');

    // Ravi blocks Asha. She is told nothing, and nothing about her client changes.
    test()->withToken($ravi)->putJson("/api/v1/blocks/{$her}")->assertNoContent();

    ['blocked' => $blocked, 'foreign' => $notMine, 'nothing' => $nothing] = blockedThreeRefusals($asha, $cid, $foreign);

    /*
     * THE ASSERTION. Diffed against each other, whole-body and whole-status -- not against a
     * literal, so a field added to the envelope tomorrow is covered by this test today, and
     * not as three `assertNotFound()`s, which would pass with a `"reason": "blocked"` sitting
     * in one of them.
     */
    expect($blocked)->toBe($notMine)
        ->and($blocked)->toBe($nothing);

    /*
     * And the shared answer is the ordinary one, named so the test says which, with its FIELD
     * SET pinned exactly: `code` and `message` and nothing else. The envelope omits `fields`
     * when empty and `retry_after` when null, so an extra key here would be a new field on the
     * refusal -- which is precisely the shape a distinguishing signal would arrive in.
     */
    expect($blocked['status'])->toBe(404)
        ->and($blocked['body']['error']['code'])->toBe('not_found')
        ->and(array_keys($blocked['body']['error']))->toBe(['code', 'message'])
        ->and(array_keys($blocked['body']))->toBe(['error']);

    /*
     * THE OTHER DIRECTION, refused BY THE SAME DETERMINATION. Ravi set the block, and blocking
     * someone also stops the blocker sending to them -- a control that silences one direction
     * while leaving the other open is one whose effect a user cannot predict.
     *
     * Asserted as byte-equality against HIS foreign/nonexistent refusals, which is what "the
     * same determination" means operationally.
     */
    $hisForeign = (int) test()->withToken($asha)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $strangerUser->id])
        ->assertOk()->json('conversation.id');

    ['blocked' => $hisBlocked, 'foreign' => $hisNotMine, 'nothing' => $hisNothing]
        = blockedThreeRefusals($ravi, $cid, $hisForeign);

    expect($hisBlocked)->toBe($hisNotMine)
        ->and($hisBlocked)->toBe($hisNothing)
        // ...and identical to hers, so neither party can tell their position in the block from
        // the answer either.
        ->and($hisBlocked)->toBe($blocked);

    expect(DB::table('messages')->where('conversation_id', $cid)->count())->toBe(0)
        ->and((int) DB::table('conversations')->where('id', $cid)->value('last_seq'))->toBe(0)
        ->and(DB::table('blocks')->where(['blocker_id' => $me, 'blocked_id' => $her])->count())->toBe(1);
});

/* A refused send allocates nothing, and leaves no hole */

it('allocates nothing on a refused send and leaves the conversation byte-unchanged', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $her, 'cid' => $cid] = pair();

    // Real history first, so "unchanged" is a claim about a conversation that has something to
    // lose.
    send($ravi, $cid, 'first')->assertCreated();
    send($asha, $cid, 'second')->assertCreated();
    send($ravi, $cid, 'third')->assertCreated();

    $before = blockedState($cid);

    test()->withToken($ravi)->putJson("/api/v1/blocks/{$her}")->assertNoContent();

    // Four refused sends, both directions, text and a reply, so the claim is not about one
    // lucky path.
    send($asha, $cid, 'let me in')->assertNotFound();
    send($asha, $cid, 'again')->assertNotFound();
    send($ravi, $cid, 'and back')->assertNotFound();
    send($ravi, $cid, 'once more')->assertNotFound();

    $after = blockedState($cid);

    /*
     * `last_seq`, `last_rev`, `last_message_at`, `last_message_preview` and
     * `last_message_sender_id` byte-unchanged, and no message row added. The whole snapshot is
     * compared rather than the five columns one at a time, so a future denormalised column is
     * covered without editing this test.
     */
    expect($after)->toBe($before)
        ->and($after['seqs'])->toBe([1, 2, 3])
        ->and(DB::table('messages')->where('conversation_id', $cid)->count())->toBe(3);

    expect($after['seqs'])->toBe(range(1, count($after['seqs'])))
        ->and(blockedReadableSeqs($ravi, $cid))->toBe([1, 2, 3])
        ->and(blockedReadableSeqs($asha, $cid))->toBe([1, 2, 3]);
});

it('classifies the refusal permanent, so an outbox parks it rather than retrying', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $her, 'cid' => $cid] = pair();

    test()->withToken($ravi)->putJson("/api/v1/blocks/{$her}")->assertNoContent();

    $response = send($asha, $cid, 'hello')->assertNotFound();

    $code = ErrorCode::from((string) $response->json('error.code'));

    expect($code)->toBe(ErrorCode::NotFound)
        ->and($code->status())->toBe(404)
        ->and($code->retryable())->toBeFalse();
});

it('evaluates the block at transmit, and unblocking needs nothing invalidated', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $her, 'cid' => $cid] = pair();

    // Composed while unblocked: the client_id is minted here, which is the moment a real
    // outbox would have written its pending row.
    $clientId = (string) Str::uuid();

    send($asha, $cid, 'before')->assertCreated();

    // The block is taken between compose and transmit.
    test()->withToken($ravi)->putJson("/api/v1/blocks/{$her}")->assertNoContent();

    send($asha, $cid, 'queued earlier', $clientId)->assertNotFound();

    expect(DB::table('messages')->where('client_id', $clientId)->count())->toBe(0);

    /*
     * The unblock is one `DELETE` and there is nothing else to reconcile: no cache, no derived
     * column on the conversation, no `rev` burned, no push. The very next attempt -- of the
     * SAME queued message, same client_id -- succeeds, which is what "nothing to invalidate"
     * means when it is tested rather than asserted.
     */
    test()->withToken($ravi)->deleteJson("/api/v1/blocks/{$her}")->assertNoContent();

    $accepted = send($asha, $cid, 'queued earlier', $clientId)->assertCreated();

    expect((int) $accepted->json('d.seq'))->toBe(2)
        ->and(blockedReadableSeqs($ravi, $cid))->toBe([1, 2]);
});

it('leaves every message either party already exchanged present and unchanged for both', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $her, 'cid' => $cid] = pair();

    foreach (['one', 'two', 'three', 'four'] as $i => $body) {
        send($i % 2 === 0 ? $ravi : $asha, $cid, $body)->assertCreated();
    }

    $before = blockedState($cid);
    $raviBefore = batchFor(sync($ravi, [$cid => 0]), $cid)['messages'];
    $ashaBefore = batchFor(sync($asha, [$cid => 0]), $cid)['messages'];

    test()->withToken($ravi)->putJson("/api/v1/blocks/{$her}")->assertNoContent();

    // Not deleted, not hidden, not altered -- in the rows and on the wire, for BOTH of them. A
    // block is not a retraction of what was already said.
    expect(blockedState($cid))->toBe($before)
        ->and(batchFor(sync($ravi, [$cid => 0]), $cid)['messages'])->toBe($raviBefore)
        ->and(batchFor(sync($asha, [$cid => 0]), $cid)['messages'])->toBe($ashaBefore);

    // And neither loses the conversation itself.
    expect(conversationIn(delta($ravi), $cid))->not->toBeNull()
        ->and(conversationIn(delta($asha), $cid))->not->toBeNull();
});
