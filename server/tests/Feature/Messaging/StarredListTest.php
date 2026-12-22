<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

/*
 * `GET /starred` -- search's list, and its own properties
 *
 * The list is not a convenience over a `starred` field on the message row: it is the entire
 * mechanism by which a star reaches another of the user's devices, because a message row is
 * composed once and broadcast to every participant and a per-reader field would force one
 * composition per recipient.
 */

/**
 * `$n` messages written straight into `messages`, with the conversation counters advanced to
 * match, and every one of them starred by `$userId`.
 *
 * Not `send()` in a loop: `throttle:send` is 120/minute, so the endpoint route would make a
 * paging test a coin flip against a rate limiter that has nothing to do with what is under
 * test. `SearchPaginationTest` seeds the same way and for the same reason.
 *
 * @return list<int> the message ids, oldest first
 */
function starredListSeed(int $conversationId, int $senderId, int $userId, int $n): array
{
    $base = (int) DB::table('conversations')->where('id', $conversationId)->value('last_seq');

    $rows = [];

    for ($i = 1; $i <= $n; $i++) {
        $rows[] = [
            'conversation_id' => $conversationId,
            'sender_id' => $senderId,
            'sender_device_id' => null,
            'client_id' => (string) Str::uuid(),
            'parent_message_id' => null,
            'seq' => $base + $i,
            'rev' => $base + $i,
            'type' => 'text',
            'body' => "starred row {$i}",
            'created_at' => now(),
            'edited_at' => null,
            'deleted_at' => null,
        ];
    }

    DB::table('messages')->insert($rows);

    DB::table('conversations')->where('id', $conversationId)->update([
        'last_seq' => $base + $n,
        'last_rev' => $base + $n,
        'last_message_at' => now(),
        'last_message_sender_id' => $senderId,
    ]);

    $ids = DB::table('messages')
        ->where('conversation_id', $conversationId)
        ->where('seq', '>', $base)
        ->orderBy('id')
        ->pluck('id')
        ->map(fn ($id): int => (int) $id)
        ->all();

    DB::table('message_stars')->insert(array_map(
        fn (int $id): array => ['message_id' => $id, 'user_id' => $userId],
        $ids,
    ));

    return $ids;
}

it('carries cid plus a message object identical to the sync batch row', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $clientId = (string) Str::uuid();
    $id = (int) send($ravi, $cid, 'the one that matters', $clientId)->json('d.message_id');

    star($ravi, $id)->assertNoContent();

    $entry = starredApi($ravi)->assertOk()->json('results.0');

    $syncRow = collect(batchFor(sync($ravi, [$cid => 0]), $cid)['messages'])
        ->firstWhere('client_id', $clientId);

    expect($syncRow)->not->toBeNull('the message was not in the sync batch, so this asserted nothing');

    // Byte-identical, not merely equivalent: key ORDER counts, so a wire field carried by one
    // path and not the other fails here rather than surfacing on a device as silence.
    expect(json_encode($entry['message']))->toBe(json_encode($syncRow));

    // The wrapper is the whole reason this is not a bare message list: `compose()`
    // deliberately does not emit `conversation_id`, and a list that spans conversations must
    // say where each entry lives or it cannot be opened. A STRING, like every other id on this
    // wire.
    expect($entry['cid'])->toBe((string) $cid);
    expect($entry['message'])->not->toHaveKey('conversation_id');
});

it('spans conversations, naming the right one for each entry', function () {
    ['ravi' => $ravi, 'cid' => $dm] = pair();

    $group = (int) createGroup($ravi, ['asha'])->assertCreated()->json('conversation.id');

    $inDm = (int) send($ravi, $dm, 'in the dm')->json('d.message_id');
    $inGroup = (int) send($ravi, $group, 'in the group')->json('d.message_id');

    star($ravi, $inDm)->assertNoContent();
    star($ravi, $inGroup)->assertNoContent();

    $entries = collect(starredApi($ravi)->assertOk()->json('results'))
        ->mapWithKeys(fn (array $entry): array => [(int) $entry['message']['id'] => $entry['cid']])
        ->all();

    expect($entries[$inDm])->toBe((string) $dm);
    expect($entries[$inGroup])->toBe((string) $group);
});

/*
 * The keyset, and the property that pays for it: entries are neither duplicated nor skipped
 * while the set is being written under the reader.
 *
 * An OFFSET could not promise this -- unstarring a row above the window shifts every later
 * page up by one and silently loses an entry. The cursor is a message id the client already
 * holds, so a row leaving the set changes nothing about where the next page starts.
 */
it('pages by keyset with no entry returned twice or skipped while stars change', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $ids = starredListSeed($cid, $raviId, $raviId, 90);

    $seen = [];
    $cursor = null;
    $mutated = false;

    for ($page = 0; $page < 12; $page++) {
        $payload = starredApi($ravi, array_filter(['limit' => 20, 'cursor' => $cursor]))->assertOk()->json();

        foreach ($payload['results'] as $entry) {
            $seen[] = (int) $entry['message']['id'];
        }

        if (! $payload['has_more']) {
            break;
        }

        $cursor = $payload['next_cursor'];

        if (! $mutated) {
            $mutated = true;

            unstar($ravi, $ids[89])->assertNoContent();
            unstar($ravi, $ids[0])->assertNoContent();

            $fresh = (int) send($ravi, $cid, 'starred mid-page')->json('d.message_id');
            star($ravi, $fresh)->assertNoContent();
        }
    }

    expect($seen)->toBe(array_values(array_unique($seen)));

    /*
     * Descending id order, every entry once. The newest IS present: it was returned on page
     * one and only unstarred afterwards, and a pager that retroactively removed it would be
     * re-reading pages it had already answered. The oldest is absent: it left the set before
     * the walk reached it. The mid-page addition is absent: it was above the cursor.
     */
    expect($seen)->toBe(array_values(array_diff(array_reverse($ids), [$ids[0]])));
});

it('clamps a page larger than the bound rather than refusing it', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    starredListSeed($cid, $raviId, $raviId, 60);

    $max = (int) config('skein.search.limit_max');

    $payload = starredApi($ravi, ['limit' => 5000])->assertOk()->json();

    expect(count($payload['results']))->toBe($max);

    // Clamped and NOT refused: a client that asks for more than the ceiling can do nothing
    // useful with an error. `/search` and `SyncRequest` agree.
    starredApi($ravi, ['limit' => 0])->assertOk();
    starredApi($ravi, ['limit' => -1])->assertOk();
});

it('returns no total count', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    starredListSeed($cid, $raviId, $raviId, 40);

    $payload = starredApi($ravi, ['limit' => 10])->assertOk()->json();

    expect(array_keys($payload))->toBe(['results', 'next_cursor', 'has_more']);

    foreach (['total', 'count', 'total_count', 'meta', 'links'] as $key) {
        expect($payload)->not->toHaveKey($key);
    }
});

it('reports next_cursor as null and has_more as false on an empty list', function () {
    ['ravi' => $ravi] = pair();

    $payload = starredApi($ravi)->assertOk()->json();

    expect($payload['results'])->toBe([]);
    expect($payload['next_cursor'])->toBeNull();
    expect($payload['has_more'])->toBeFalse();
});

/*
 * A tombstone never appears, and it is guarded twice: `DeleteMessage` removes the rows inside
 * its tombstone transaction, and `ListStarred` carries `m.deleted_at IS NULL` anyway. Either
 * alone is one refactor from a starred list of tombstones -- so this asserts the outcome with
 * BOTH in place, and separately with only the second, by writing a star straight into the
 * table behind a message the delete already passed over.
 */
it('never lists a tombstoned message, even one whose star was written behind the delete', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $kept = (int) send($ravi, $cid, 'keep')->json('d.message_id');
    $deleted = (int) send($ravi, $cid, 'goes')->json('d.message_id');

    star($ravi, $kept)->assertNoContent();
    star($ravi, $deleted)->assertNoContent();

    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$deleted}")->assertOk();

    expect(starredIds($ravi))->toBe([$kept]);

    // The delete-side rule is bypassed on purpose: the WHERE clause is the second guard and
    // must hold on its own.
    DB::table('message_stars')->insert(['message_id' => $deleted, 'user_id' => $raviId]);

    expect(starredIds($ravi))->toBe([$kept]);
});

it('refuses a non-integer cursor rather than silently ignoring it', function () {
    ['ravi' => $ravi] = pair();

    starredApi($ravi, ['cursor' => 'abc'])->assertStatus(422);
});
