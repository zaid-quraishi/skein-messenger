<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

/*
 * Keyset pagination
 *
 * The cursor is a row id, `ORDER BY id DESC`, `WHERE id < :cursor`.
 */

/**
 * `$n` matching rows written straight into `messages`, with the conversation counters advanced
 * to match.
 *
 * Not `send()` 120 times: `throttle:send` is 120/minute, so the endpoint route would make this
 * test a coin flip against its own rate limiter, and the thing under test is paging rather
 * than the send path. `withMessages()` is no use either -- its bodies are fixed ("fixture
 * message N") and this needs a nonce.
 *
 * @return list<int> the ids, oldest first
 */
function searchSeedMatching(int $conversationId, int $senderId, string $term, int $n): array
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
            'body' => "row {$i} {$term}",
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

    return DB::table('messages')
        ->where('conversation_id', $conversationId)
        ->where('seq', '>', $base)
        ->orderBy('id')
        ->pluck('id')
        ->map(fn ($id): int => (int) $id)
        ->all();
}

it('pages 120 matching rows into four full pages and terminates', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $term = 'zqp'.Str::lower(Str::random(12));

    searchSeedMatching($cid, $raviId, $term, 120);

    $seen = [];
    $sizes = [];
    $cursor = null;
    $requests = 0;

    do {
        $payload = searchApi($ravi, $term, $cursor === null ? [] : ['cursor' => $cursor])
            ->assertOk()->json();

        $ids = array_map(static fn (array $r): int => (int) $r['message']['id'], $payload['results']);

        $requests++;
        $sizes[] = count($ids);
        $seen = array_merge($seen, $ids);
        $cursor = $payload['next_cursor'];
    } while ($payload['has_more'] && $requests < 20);

    // FOUR pages of results, 120 distinct ids, strictly descending, and the loop terminates.
    expect(array_filter($sizes))->toBe([0 => 30, 1 => 30, 2 => 30, 3 => 30]);
    expect($seen)->toHaveCount(120);
    expect(array_unique($seen))->toHaveCount(120);

    $descending = $seen;
    rsort($descending);
    expect($seen)->toBe($descending);

    /*
     * 4.4 says `has_more` is false "on the last" page. With 120 rows and a page size of 30 the
     * fourth page is exactly full, and `has_more` is `count === limit` -- so it reports "there
     * may be more" and a fifth, empty request closes the sequence.
     */
    expect($requests)->toBe(5);
    expect($payload['has_more'])->toBeFalse();
    expect($payload['results'])->toBe([]);
    expect($payload['next_cursor'])->toBeNull();
});

it('reports has_more false on an under-full page without a second request', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $term = 'zqp'.Str::lower(Str::random(12));

    searchSeedMatching($cid, $raviId, $term, 100);

    // 100 rows at 30: the fourth page carries 10, is under-full, and is terminal on its own --
    // the ordinary case, and the one that makes the empty fifth request above an edge rather
    // than the rule.
    $cursor = null;
    $requests = 0;

    do {
        $payload = searchApi($ravi, $term, $cursor === null ? [] : ['cursor' => $cursor])
            ->assertOk()->json();

        $requests++;
        $cursor = $payload['next_cursor'];
    } while ($payload['has_more'] && $requests < 20);

    expect($requests)->toBe(4);
    expect($payload['results'])->toHaveCount(10);
    expect($payload['has_more'])->toBeFalse();
});

it('neither duplicates nor skips a row when the corpus moves between pages', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $term = 'zqp'.Str::lower(Str::random(12));

    $ids = searchSeedMatching($cid, $raviId, $term, 40);

    $first = searchApi($ravi, $term, ['limit' => 10])->assertOk()->json();
    $firstIds = array_map(static fn (array $r): int => (int) $r['message']['id'], $first['results']);
    $cursor = (int) $first['next_cursor'];

    expect($firstIds)->toHaveCount(10);

    // Three writes between the pages, one of each kind.
    $inserted = (int) send($ravi, $cid, "inserted {$term}")->assertCreated()->json('d.message_id');

    $edited = $ids[3];   // well below the cursor
    $deleted = $ids[7];  // likewise

    DB::table('messages')->where('id', $edited)->update([
        'body' => "edited {$term}",
        'edited_at' => now(),
        'rev' => DB::raw('rev + 1000'),
    ]);

    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$deleted}")->assertOk();

    $seen = $firstIds;

    do {
        $payload = searchApi($ravi, $term, ['limit' => 10, 'cursor' => $cursor])->assertOk()->json();
        $page = array_map(static fn (array $r): int => (int) $r['message']['id'], $payload['results']);

        // Everything a later page returns is strictly below the cursor it was given, which is
        // what makes "no row already returned is returned again" a property of the key rather
        // than of bookkeeping.
        foreach ($page as $id) {
            expect($id)->toBeLessThan($cursor);
        }

        $seen = array_merge($seen, $page);
        $cursor = $payload['next_cursor'] === null ? $cursor : (int) $payload['next_cursor'];
    } while ($payload['has_more']);

    expect(array_unique($seen))->toHaveCount(count($seen));

    // The insert landed ABOVE the first page's cursor, so it is correctly absent from every
    // later page -- a keyset continues from a position, so a row added at the head of the
    // ordering is not "skipped", it is before the window the client is already past.
    expect($seen)->not->toContain($inserted);

    // The still-matching edited row is still there; the deleted one is gone.
    expect($seen)->toContain($edited);
    expect($seen)->not->toContain($deleted);
    expect($seen)->toHaveCount(39);
});

it('clamps an over-large limit rather than refusing it', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $term = 'zqp'.Str::lower(Str::random(12));

    searchSeedMatching($cid, $raviId, $term, 80);

    $max = (int) config('skein.search.limit_max');

    $huge = searchApi($ravi, $term, ['limit' => 100_000])->assertOk()->json();

    expect($huge['results'])->toHaveCount($max);
    expect($huge['has_more'])->toBeTrue();

    // ...and no request obtains an unbounded page.
    expect(searchApi($ravi, $term, ['limit' => $max + 1])->assertOk()->json('results'))->toHaveCount($max);

    // A limit below the ceiling is honoured as asked.
    expect(searchApi($ravi, $term, ['limit' => 7])->assertOk()->json('results'))->toHaveCount(7);

    // Zero and negative clamp UP to one rather than returning an empty page, which would look
    // identical to "nothing matched".
    expect(searchApi($ravi, $term, ['limit' => 0])->assertOk()->json('results'))->toHaveCount(1);
    expect(searchApi($ravi, $term, ['limit' => -5])->assertOk()->json('results'))->toHaveCount(1);
});

it('defaults to the configured page size', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $term = 'zqp'.Str::lower(Str::random(12));

    searchSeedMatching($cid, $raviId, $term, 45);

    expect(searchApi($ravi, $term)->assertOk()->json('results'))
        ->toHaveCount((int) config('skein.search.page_size'));
});

it('computes no total anywhere in the response', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $term = 'zqp'.Str::lower(Str::random(12));

    searchSeedMatching($cid, $raviId, $term, 60);

    $payload = searchApi($ravi, $term)->assertOk()->json();

    /*
     * Exactly three keys. A count over a full-text match set is unbounded work for a number no
     * part of the interface needs -- and it is a SECOND query, costing more than the page it
     * would decorate.
     */
    expect(array_keys($payload))->toBe(['results', 'next_cursor', 'has_more']);

    foreach (['total', 'count', 'total_count', 'result_count', 'matches'] as $forbidden) {
        expect($payload)->not->toHaveKey($forbidden);
    }

    // The response reports the rows it carries and whether more exist. Nothing in it says how
    // many there are altogether.
    expect($payload['has_more'])->toBeTrue();
});

it('carries the cursor and the ids as strings on the wire', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $term = 'zqp'.Str::lower(Str::random(12));

    searchSeedMatching($cid, $raviId, $term, 3);

    $payload = searchApi($ravi, $term)->assertOk()->json();

    expect($payload['next_cursor'])->toBeString();
    // ...and it is the LAST row's id, not an opaque token minted from one.
    expect($payload['next_cursor'])
        ->toBe((string) $payload['results'][count($payload['results']) - 1]['message']['id']);
});
