<?php

declare(strict_types=1);

use App\Jobs\FanOutMessage;
use App\Models\Message;
use App\Models\User;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

/*
 * Reactions and the parent on the wire
 *
 * The media lesson restated. A device that receives `reactions` on `msg.new` and not in a
 * `/sync` batch renders the chips live and loses them on every reconnect, FOREVER -- because a
 * wire-shape mismatch on this codebase surfaces as silence, not as an error: `SyncEngine`'s
 * `runCatching` swallows the throw, the batch never applies, and the cursor never advances past
 * that `rev`.
 */

/** One reaction row, with an explicit `created_at` when the test is about order. */
function giveReaction(int $messageId, int $userId, string $emoji, ?string $createdAt = null): void
{
    DB::table('reactions')->insert(array_filter([
        'message_id' => $messageId,
        'user_id' => $userId,
        'emoji' => $emoji,
        'created_at' => $createdAt,
    ], fn ($value) => $value !== null));
}

/**
 * The `msg.new` payload for one message, captured off the broadcaster.
 *
 * Declared here rather than reused from AttachmentWireTest: a helper declared in a test file
 * is visible only to files loaded into the same process, which is every file in a serial run
 * and an arbitrary subset under `--parallel`.
 *
 * @return array<string, mixed>
 */
function reactionMsgNew(int $messageId, int $cid): array
{
    $recorder = recordBroadcasts();

    (new FanOutMessage($messageId, $cid))->handle();

    $frame = collect($recorder->sent)->firstWhere('event', 'msg.new');

    expect($frame)->not->toBeNull('no msg.new frame was broadcast, so this asserted nothing');

    return $frame['payload']['d'];
}

/**
 * One row out of a `/sync` batch, by client_id.
 *
 * @return array<string, mixed>
 */
function reactionSyncRow(string $token, int $cid, string $clientId): array
{
    $row = collect(batchFor(sync($token, [$cid => 0]), $cid)['messages'])
        ->firstWhere('client_id', $clientId);

    expect($row)->not->toBeNull('the message was not in the sync batch, so this asserted nothing');

    return $row;
}

/**
 * A plain text send, returning both identifiers.
 *
 * @return array{client_id: string, message_id: int}
 */
function textMessage(string $token, int $cid, string $body = 'hello world'): array
{
    $clientId = (string) Str::uuid();

    send($token, $cid, $body, clientId: $clientId)->assertCreated();

    return [
        'client_id' => $clientId,
        'message_id' => (int) DB::table('messages')->where('client_id', $clientId)->value('id'),
    ];
}

it('serialises the same reactions list on msg new and in a sync batch', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    ['client_id' => $clientId, 'message_id' => $messageId] = textMessage($ravi, $cid);

    giveReaction($messageId, $raviId, '👍');
    giveReaction($messageId, $ashaId, '❤️');

    $frame = reactionMsgNew($messageId, $cid);
    $row = reactionSyncRow($ravi, $cid, $clientId);

    expect($frame)->toHaveKey('reactions');
    expect($row)->toHaveKey('reactions');

    // Byte-identical, not merely equivalent: encoded, so key ORDER and list order both count.
    // A client decoding one shape and not the other is the whole failure this file exists to
    // prevent.
    expect(json_encode($row['reactions'], JSON_THROW_ON_ERROR))
        ->toBe(json_encode($frame['reactions'], JSON_THROW_ON_ERROR));

    // And the whole row, which is the stronger claim.
    expect(json_encode($row, JSON_THROW_ON_ERROR))->toBe(json_encode($frame, JSON_THROW_ON_ERROR));
});

it('carries a user_id and an emoji and nothing else', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    ['client_id' => $clientId, 'message_id' => $messageId] = textMessage($ravi, $cid);

    giveReaction($messageId, $raviId, '👍');

    $reactions = reactionSyncRow($ravi, $cid, $clientId)['reactions'];

    expect($reactions)->toHaveCount(1);
    expect(array_keys($reactions[0]))->toBe(['user_id', 'emoji']);

    // No reaction identifier, no timestamp, no display name, no avatar reference, no count. A
    // name on the wire would have to be rewritten in every stored row on every device the day
    // it changed; a count is derived by the renderer that needs it.
    expect(json_encode($reactions, JSON_THROW_ON_ERROR))->not->toContain('created_at');

    // A STRING, the one id on this row that is not a JSON number. The chip compares it against
    // the device's own identity and never does arithmetic with it, and `WireReaction.userId`
    // is a `String`.
    expect($reactions[0]['user_id'])->toBeString()->toBe((string) $raviId);
    expect($reactions[0]['emoji'])->toBe('👍');
});

it('carries no reactions key at all on an unreacted row', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    ['client_id' => $clientId, 'message_id' => $messageId] = textMessage($ravi, $cid);

    // ABSENT, never "reactions": []. The attachment key's rule, for the same reason: an
    // unreacted message is the overwhelming majority of every batch, and the difference is ~16
    // bytes x 200 rows x every sync.
    expect(reactionMsgNew($messageId, $cid))->not->toHaveKey('reactions');
    expect(reactionSyncRow($ravi, $cid, $clientId))->not->toHaveKey('reactions');
});

it('carries no reactions key on a tombstone whatever the table holds', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    ['client_id' => $clientId, 'message_id' => $messageId] = textMessage($ravi, $cid);

    giveReaction($messageId, $raviId, '👍');
    giveReaction($messageId, $ashaId, '❤️');

    // Tombstoned by hand and the rows deliberately LEFT IN PLACE.
    DB::table('messages')->where('id', $messageId)->update(['deleted_at' => now(), 'body' => null]);

    expect(reactionMsgNew($messageId, $cid))->not->toHaveKey('reactions');
    expect(reactionSyncRow($ravi, $cid, $clientId))->not->toHaveKey('reactions');

    expect(DB::table('reactions')->where('message_id', $messageId)->count())
        ->toBe(2, 'the fixture must still hold rows, or this asserted nothing');
});

/* The twelfth key is on every row, without exception */

it('carries parent_message_id on every row including system rows and tombstones', function () {
    ['ravi' => $ravi] = pair();

    $groupId = (int) createGroup($ravi, [], 'Sunday football')->assertCreated()->json('conversation.id');

    ['message_id' => $parentId] = textMessage($ravi, $groupId, 'the original');

    // Group 5 adds `parent_message_id` to the send request; this group only serialises the
    // column, so the fixture writes it directly.
    ['client_id' => $replyClientId] = textMessage($ravi, $groupId, 'the answer');
    DB::table('messages')->where('client_id', $replyClientId)->update(['parent_message_id' => $parentId]);

    ['message_id' => $goneId] = textMessage($ravi, $groupId, 'regrets');
    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$goneId}")->assertOk();

    $rows = collect(batchFor(sync($ravi, [$groupId => 0]), $groupId)['messages']);

    // The fixture is only evidence if it actually contains all four shapes.
    expect($rows->pluck('type'))->toContain('system');
    expect($rows->firstWhere('id', $goneId)['deleted_at'])->not->toBeNull();

    // Present on EVERY row, null where there is no parent -- a column of the message, carried
    // as the column is, exactly as `edited_at` and `deleted_at` are. Never conditional, so a
    // client has one decoder. Collected rather than looped so a failure names the row types
    // that lost the key.
    $missing = $rows->reject(fn (array $row) => array_key_exists('parent_message_id', $row))
        ->map(fn (array $row) => $row['type'].'#'.$row['id'])
        ->values();

    expect($missing->all())->toBe([]);

    expect($rows->firstWhere('client_id', $replyClientId)['parent_message_id'])->toBe($parentId);
    expect($rows->firstWhere('id', $goneId)['parent_message_id'])->toBeNull();
    expect($rows->firstWhere('type', 'system')['parent_message_id'])->toBeNull();

    // And on the socket path too, for the row type that has historically been the exception
    // nobody modelled.
    expect(reactionMsgNew((int) $rows->firstWhere('type', 'system')['id'], $groupId))
        ->toHaveKey('parent_message_id');
});

it('orders the list by created_at then user_id, identically on every serialisation', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    ['client_id' => $clientId, 'message_id' => $messageId] = textMessage($ravi, $cid);

    // Two more reactors, through the factory rather than the auth flow: the FK is on `users`,
    // not on `participants`, and a departed member's reactions survive anyway.
    $ids = collect([$raviId, $ashaId, (int) User::factory()->create()->id, (int) User::factory()->create()->id])
        ->sort()->values()->all();

    // Inserted in ASCENDING user id order, with timestamps that put them in a different order
    // entirely -- so a query that lost its ORDER BY, or kept only `user_id`, returns the
    // insertion order and fails below. The middle two share a `created_at` to the millisecond,
    // which is what exercises the `user_id` tie-break that `timestamptz(3)` makes reachable.
    $base = '2026-08-10 12:00:00';

    giveReaction($messageId, $ids[0], '1️⃣', $base.'.030');
    giveReaction($messageId, $ids[1], '2️⃣', $base.'.010');
    giveReaction($messageId, $ids[2], '3️⃣', $base.'.010');
    giveReaction($messageId, $ids[3], '4️⃣', $base.'.000');

    $first = reactionSyncRow($ravi, $cid, $clientId);

    expect(collect($first['reactions'])->pluck('user_id')->all())->toBe([
        (string) $ids[3],   // .000
        (string) $ids[1],   // .010, lower user id
        (string) $ids[2],   // .010, higher user id
        (string) $ids[0],   // .030
    ]);

    // Two serialisations of an unchanged message are byte-identical. Without a total order
    // this is whatever the planner returned last, and a client diffing against a recorded
    // golden file sees a spurious change.
    $second = reactionSyncRow($ravi, $cid, $clientId);

    expect(json_encode($second, JSON_THROW_ON_ERROR))->toBe(json_encode($first, JSON_THROW_ON_ERROR));

    // And the socket path produces the same bytes as both.
    expect(json_encode(reactionMsgNew($messageId, $cid)['reactions'], JSON_THROW_ON_ERROR))
        ->toBe(json_encode($first['reactions'], JSON_THROW_ON_ERROR));
});

/* One query per batch, not one per row */

it('issues one reaction query for a batch of forty reacted rows', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $seq = (int) DB::table('messages')->where('conversation_id', $cid)->max('seq');

    for ($i = 1; $i <= 40; $i++) {
        $message = Message::factory()->create([
            'conversation_id' => $cid,
            'sender_id' => $raviId,
            'seq' => $seq + $i,
            'rev' => $seq + $i,
        ]);

        giveReaction((int) $message->id, $raviId, '👍');
    }

    $reactionQueries = 0;

    DB::listen(function ($query) use (&$reactionQueries) {
        if (str_contains(strtolower($query->sql), 'from reactions')) {
            $reactionQueries++;
        }
    });

    $batch = batchFor(sync($ravi, [$cid => 0]), $cid);

    expect(collect($batch['messages'])->filter(fn ($m) => isset($m['reactions'])))->toHaveCount(40);

    // A sync batch is up to 200 messages and runs on cold start, on socket subscribe, on every
    // foreground and on every push wake. One query per row is 200 round trips on the hottest
    // path in the product. `message_id` is the reactions PK's leading column, so the one query
    // is an index range scan.
    expect($reactionQueries)->toBe(1);
});
