<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Route;

/** @return array<string, mixed> the whole error body, for a byte comparison */
function perFieldRefusal(string $token, string $path, array $payload): array
{
    return test()->withToken($token)->putJson($path, $payload)
        ->assertNotFound()
        ->json();
}

/** The `throttle:` middleware a named route actually carries. */
function perFieldThrottles(string $name): array
{
    return array_values(array_filter(
        Route::getRoutes()->getByName($name)->gatherMiddleware(),
        fn ($m) => is_string($m) && str_starts_with($m, 'throttle:'),
    ));
}

it('answers one byte-identical 404 for every way the conversation can be unreachable', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();
    ['token' => $stranger] = signIn('stranger@example.com', 'stranger');

    $group = (int) createGroup($ravi, ['asha'])->assertCreated()->json('conversation.id');
    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$group}/participants/me")->assertSuccessful();

    foreach ([
        'folder' => ['folder_id' => null],
        'archived' => ['archived' => true],
    ] as $field => $payload) {
        $nonParticipant = perFieldRefusal($stranger, "/api/v1/conversations/{$cid}/{$field}", $payload);
        $departed = perFieldRefusal($asha, "/api/v1/conversations/{$group}/{$field}", $payload);
        $nothing = perFieldRefusal($ravi, "/api/v1/conversations/999999/{$field}", $payload);

        expect($departed)->toBe($nonParticipant)
            ->and($nothing)->toBe($nonParticipant)
            ->and($nonParticipant['error']['code'])->toBe('not_found');
    }
});

it('refuses a foreign folder and an unknown folder identically', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'asha' => $asha, 'cid' => $cid] = pair();

    $hers = (int) test()->withToken($asha)->postJson('/api/v1/folders', ['name' => 'Hers'])->json('id');

    $foreign = perFieldRefusal($ravi, "/api/v1/conversations/{$cid}/folder", ['folder_id' => $hers]);
    $unknown = perFieldRefusal($ravi, "/api/v1/conversations/{$cid}/folder", ['folder_id' => 999_999]);

    // Neither reveals whether the named folder exists.
    expect($unknown)->toBe($foreign);

    expect(DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $me])->value('folder_id'))
        ->toBeNull();
});

it('is idempotent in both directions for both fields', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'cid' => $cid] = pair();

    $folder = (int) test()->withToken($ravi)->postJson('/api/v1/folders', ['name' => 'Work'])->json('id');

    $file = fn (?int $id) => test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/folder", ['folder_id' => $id])->assertNoContent();

    $file($folder);
    $file($folder);

    expect((int) DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $me])
        ->value('folder_id'))->toBe($folder);

    $file(null);
    $file(null);

    expect(DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $me])
        ->value('folder_id'))->toBeNull();

    $archive = fn (bool $on) => test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/archived", ['archived' => $on])->assertNoContent();

    $archive(true);
    $first = DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $me])->value('archived_at');
    $archive(true);

    expect(DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $me])->value('archived_at'))
        ->toBe($first);

    $archive(false);
    $archive(false);

    expect(DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $me])->value('archived_at'))
        ->toBeNull();
});

it('discards a client-supplied archived_at and stores the value the server computed', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'cid' => $cid] = pair();

    $theirs = '2001-01-01T00:00:00.000Z';

    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/archived", [
        'archived' => true,
        'archived_at' => $theirs,
    ])->assertNoContent();

    $stored = DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $me])->value('archived_at');

    // The instant is server-derived, and it is the one value the whole derivation depends on
    // -- a client supplying it would be supplying a clock the server cannot trust.
    expect($stored)->not->toContain('2001')
        ->and((int) DB::scalar(
            'SELECT (archived_at >= now() - interval \'1 minute\')::int FROM participants
              WHERE conversation_id = ? AND user_id = ?',
            [$cid, $me],
        ))->toBe(1);
});

it('gives neither setter a limiter of its own', function () {
    // `/pinned` and `/muted` are the house style, and these two ride exactly the same blanket
    // bucket. `throttle:api` is prepended globally rather than named on the route, so the
    // assertion is that the route names NOTHING.
    expect(perFieldThrottles('conversations.folder'))->toBe(perFieldThrottles('conversations.pinned'))->toBe([])
        ->and(perFieldThrottles('conversations.archived'))->toBe(perFieldThrottles('conversations.muted'))->toBe([])
        ->and(perFieldThrottles('folders.store'))->toBe(['throttle:folders'])
        ->and(perFieldThrottles('scheduled.index'))->toBe(['throttle:scheduling'])
        ->and(perFieldThrottles('scheduled.destroy'))->toBe(['throttle:scheduling'])
        // The park is a send by route and by cost, so it stays on the send bucket.
        ->and(perFieldThrottles('messages.store'))->toBe(['throttle:send']);
});

it('leaves the send, react, sync and search allowances alone when the folders bucket is exhausted', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    // Thirty a minute, then the thirty-first is refused.
    for ($i = 1; $i <= 30; $i++) {
        test()->withToken($ravi)->postJson('/api/v1/folders', ['name' => "F{$i}"]);
    }

    test()->withToken($ravi)->postJson('/api/v1/folders', ['name' => 'over'])
        ->assertStatus(429)
        ->assertJsonPath('error.code', 'rate_limited');

    // Separate buckets, separate keys: nothing above spent any of these.
    send($ravi, $cid, 'still sending')->assertCreated();
    searchApi($ravi, 'sending')->assertOk();
    test()->withToken($ravi)->postJson('/api/v1/sync', ['v' => 1, 't' => 'sync.request', 'd' => ['cursors' => []]])
        ->assertOk();

    // And the two setters, which have no bucket of their own, are unaffected.
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/archived", ['archived' => true])
        ->assertNoContent();
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/folder", ['folder_id' => null])
        ->assertNoContent();
});
