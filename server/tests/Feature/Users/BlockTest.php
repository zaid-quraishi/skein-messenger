<?php

declare(strict_types=1);

use Illuminate\Database\QueryException;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Route;

/** @return array<string, mixed> the `GET /blocks` body */
function blockList(string $token): array
{
    return test()->withToken($token)->getJson('/api/v1/blocks')->assertOk()->json();
}

function blockUser(string $token, int $userId): void
{
    test()->withToken($token)->putJson("/api/v1/blocks/{$userId}")->assertNoContent();
}

function unblockUser(string $token, int $userId): void
{
    test()->withToken($token)->deleteJson("/api/v1/blocks/{$userId}")->assertNoContent();
}

function blockRowCount(int $blockerId, int $blockedId): int
{
    return DB::table('blocks')
        ->where(['blocker_id' => $blockerId, 'blocked_id' => $blockedId])
        ->count();
}

it('blocks idempotently and directionally, leaving exactly one row', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'asha_id' => $her] = pair();

    // Twice. Neither is an error -- the primary key is the idempotency, so the second call
    // does not need to be recognised as a retry.
    blockUser($ravi, $her);
    blockUser($ravi, $her);

    expect(blockRowCount($me, $her))->toBe(1)
        // Directed: blocking is not mutual, and she has blocked nobody.
        ->and(blockRowCount($her, $me))->toBe(0);
});

it('unblocks idempotently, including a user who was never blocked', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'asha' => $asha, 'asha_id' => $her] = pair();
    ['user' => $strangerUser] = signIn('stranger@example.com', 'stranger');

    // Never blocked at all: a zero-row DELETE is a success, not a 404.
    unblockUser($ravi, (int) $strangerUser->id);
    unblockUser($ravi, (int) $strangerUser->id);

    blockUser($ravi, $her);
    unblockUser($ravi, $her);
    unblockUser($ravi, $her);

    expect(blockRowCount($me, $her))->toBe(0)
        // And her own list was never touched by any of it.
        ->and(blockList($asha)['blocks'])->toBe([]);
});

it('makes a self-block unrepresentable and leaves Saved Messages sending', function () {
    ['ravi' => $ravi, 'ravi_id' => $me] = pair();

    /*
     * The CONSTRAINT, not the action. `blocks_not_self` has to hold against any writer -- a
     * future action, a console command, a migration backfill -- and a test that only exercised
     * `BlockUser`'s `u.id <> :me` predicate would pass just as happily with the CHECK dropped.
     *
     * Wrapped in `DB::transaction()` so the violation rolls back to a SAVEPOINT: a failed
     * statement poisons a Postgres transaction, and `RefreshDatabase` has this whole test
     * inside one.
     */
    expect(fn () => DB::transaction(fn () => DB::insert(
        'INSERT INTO blocks (blocker_id, blocked_id) VALUES (:a, :b)',
        ['a' => $me, 'b' => $me],
    )))->toThrow(QueryException::class);

    // And the ordinary route is silent about it rather than 500-ing: a 5xx is RETRYABLE under
    // `ErrorCode::retryable()`, so a client outbox would retry a client bug forever.
    test()->withToken($ravi)->putJson("/api/v1/blocks/{$me}")->assertNoContent();

    expect(blockRowCount($me, $me))->toBe(0)
        ->and(blockList($ravi)['blocks'])->toBe([]);

    /*
     * The reason any of that matters. Saved Messages is a REAL `dm` with the user as its only
     * participant, so a representable self-block would silence a user's own notes tool through
     * the very `NOT EXISTS` that enforces every other block.
     */
    $saved = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $me])
        ->assertOk()->json('conversation.id');

    send($ravi, $saved, 'a note to myself')->assertCreated();

    expect(DB::table('messages')->where('conversation_id', $saved)->count())->toBe(1);
});

it('returns only the caller own blocks, with the user records they name', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $me, 'asha_id' => $her, 'cid' => $cid] = pair();
    ['user' => $strangerUser] = signIn('stranger@example.com', 'stranger');

    blockUser($ravi, $her);

    // She blocks someone too, so "only the caller's own" is a real filter here rather than a
    // claim about an otherwise-empty table.
    blockUser($asha, (int) $strangerUser->id);

    $mine = blockList($ravi);

    expect($mine['blocks'])->toHaveCount(1)
        ->and($mine['blocks'][0]['user_id'])->toBe($her)
        ->and($mine['blocks'][0]['created_at'])->not->toBeNull();

    // The rider: enough of the record to render the row without a request per entry -- and the
    // SAME shape the roster endpoint returns for the same user, asserted as a key-set equality
    // rather than a literal list, so the two cannot drift apart when a profile field is added
    // to one of them.
    $roster = test()->withToken($ravi)->getJson("/api/v1/conversations/{$cid}/participants")
        ->assertOk()->json('users');

    $hersFromRoster = collect($roster)->firstWhere('id', $her);

    expect($mine['users'])->toHaveCount(1)
        ->and($mine['users'][0])->toBe($hersFromRoster);

    $hers = blockList($asha);

    expect($hers['blocks'])->toHaveCount(1)
        ->and($hers['blocks'][0]['user_id'])->toBe((int) $strangerUser->id)
        ->and(collect($hers['blocks'])->pluck('user_id')->all())->not->toContain($me);
});

it('registers no route by which a user can learn who has blocked them', function () {
    $blockRoutes = collect(Route::getRoutes()->getRoutes())
        ->map(fn ($route) => $route->methods()[0].' /'.ltrim($route->uri(), '/'))
        ->filter(fn (string $signature) => str_contains(strtolower($signature), 'block'))
        ->values()
        ->sort()
        ->values()
        ->all();

    expect($blockRoutes)->toBe([
        'DELETE /api/v1/blocks/{userId}',
        'GET /api/v1/blocks',
        'PUT /api/v1/blocks/{userId}',
    ]);
});
