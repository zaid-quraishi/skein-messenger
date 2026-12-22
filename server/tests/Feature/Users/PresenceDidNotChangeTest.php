<?php

declare(strict_types=1);

use App\Models\User;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;

/**
 * The user rider entry a delta carries for one id, or null. Declared locally -- `AboutTest`
 * has its own `deliveredUser()`, and a helper declared in a test file is visible only to files
 * loaded into the same process, which is every file serially and an arbitrary subset under
 * --parallel.
 *
 * @param  array<string, mixed>  $payload
 * @return array<string, mixed>|null
 */
function presenceDeliveredUser(array $payload, int $userId): ?array
{
    foreach ($payload['users'] as $user) {
        if ($user['id'] === $userId) {
            return $user;
        }
    }

    return null;
}

it('does not move users.updated_at when the visibility setting changes', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    // The write uses the DATABASE clock, which Carbon's travel() cannot move -- so rewind the
    // row and assert nothing pulled it forward. `AboutTest` uses the same technique for the
    // opposite assertion, which is the point: there the bump is the feature, here its absence
    // is.
    DB::update("UPDATE users SET updated_at = now() - interval '1 hour' WHERE id = :id", ['id' => $raviUser->id]);
    $before = User::query()->findOrFail($raviUser->id)->updated_at;

    presenceSetVisibility($ravi, 'nobody')->assertOk();
    presenceSetVisibility($ravi, 'everyone')->assertOk();
    presenceSetVisibility($ravi, 'nobody')->assertOk();

    $row = User::query()->findOrFail($raviUser->id);

    expect($row->presence_visibility)->toBe('nobody')
        ->and($row->updated_at->equalTo($before))->toBeTrue();
});

it('delivers no user row to anyone on account of a visibility change', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId] = pair();

    $cursor = agePriorState();

    presenceSetVisibility($ravi, 'nobody')->assertOk();

    // The actor's own second-device view, and the peer's. Neither receives the record, because
    // nothing marked it changed -- there is no filter here doing the withholding, which is
    // what makes the guarantee durable.
    expect(presenceDeliveredUser(delta($ravi, ['since' => $cursor]), $raviId))->toBeNull()
        ->and(presenceDeliveredUser(delta($asha, ['since' => $cursor]), $raviId))->toBeNull();
});

it('keeps both user shapes equal and free of the setting', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId] = pair();

    // `Present::user()` -- the shape that answers the edit on the editing device.
    $edited = test()->withToken($asha)
        ->patchJson('/api/v1/me/profile', ['about' => 'Building small things carefully.'])
        ->assertOk()
        ->json('user');

    // `ConversationSerialiser::users()` -- the shape that reaches every peer.
    $delivered = presenceDeliveredUser(delta($ravi), $ashaId);

    expect($delivered)->not->toBeNull();

    $editedKeys = array_keys($edited);
    $deliveredKeys = array_keys((array) $delivered);
    sort($editedKeys);
    sort($deliveredKeys);

    expect($deliveredKeys)->toBe($editedKeys)
        // BY NAME, on top of the equality, because adding the setting to BOTH shapes would
        // satisfy the equality while shipping every peer a value that states whether a user
        // hides -- which is itself the disclosure the setting exists to prevent.
        ->and($editedKeys)->not->toContain('presence_visibility')
        ->and($deliveredKeys)->not->toContain('presence_visibility')
        // The same prohibition for the field presence is DERIVED from.
        ->and($editedKeys)->not->toContain('last_seen_at')
        ->and($deliveredKeys)->not->toContain('last_seen_at');
});

it('writes nothing, queues nothing and broadcasts nothing when presence is read', function () {
    Queue::fake();
    $broadcasts = recordBroadcasts();

    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    $peer = presencePeer($ravi, 'peer@example.com', 'peer_one');

    // One warm-up request first, and it is an honest part of the assertion rather than a way
    // to hide one: `TouchDeviceLastSeen` refreshes the REQUESTER's own `last_seen_at` on every
    // authenticated request in the product, throttled by a cache key to one write per device
    // per heartbeat interval. Priming that key isolates what the ROUTE does from what every
    // authenticated request already does.
    test()->withToken($ravi)->getJson('/api/v1/devices')->assertOk();

    Queue::fake();

    $writes = [];
    $observed = 0;
    DB::listen(function ($query) use (&$writes, &$observed) {
        $observed++;

        if (preg_match('/^\s*(insert|update|delete|create|alter|drop)\b/i', $query->sql) !== 1) {
            return;
        }

        /*
         * Sanctum stamps `personal_access_tokens.last_used_at` on every authenticated request
         * in the product, which is bookkeeping about the CREDENTIAL and not about presence.
         */
        if (preg_match('/^\s*update\s+"?personal_access_tokens"?/i', $query->sql) === 1) {
            return;
        }

        $writes[] = trim($query->sql);
    });

    presenceApi($ravi, $peer['id'])->assertOk();

    expect($writes)->toBe([])
        // The listener DID see this request, so the emptiness above is a fact about the route
        // rather than about a listener that never fired -- which is the way an assertion like
        // this normally rots.
        ->and($observed)->toBeGreaterThan(0)
        ->and($broadcasts->sent)->toBe([]);

    Queue::assertNothingPushed();
});

it('serves the presence aggregate from the index that already existed', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    $peer = presencePeer($ravi, 'peer@example.com', 'peer_one');

    // Enough rows for the planner's estimates to be about this table rather than about a
    // three-row one, plus `ANALYZE` so they are estimates at all.
    DB::statement(<<<'SQL'
        INSERT INTO devices (user_id, name, platform, last_seen_at, created_at, updated_at)
        SELECT :id, 'seed-' || g, 'android', now() - (g || ' minutes')::interval, now(), now()
          FROM generate_series(1, 400) g
    SQL, ['id' => $peer['id']]);

    DB::statement('ANALYZE devices');

    // `LOCAL`, so it is confined to the transaction `RefreshDatabase` already wraps this test
    // in.
    DB::statement('SET LOCAL enable_seqscan = off');

    $plan = implode("\n", array_map(
        static fn (object $row): string => (string) $row->{'QUERY PLAN'},
        DB::select(
            'EXPLAIN SELECT MAX(last_seen_at) FROM devices WHERE user_id = :id AND revoked_at IS NULL',
            ['id' => $peer['id']],
        ),
    ));

    // `devices_user_listing_idx (user_id, last_seen_at DESC, created_at DESC) WHERE revoked_at
    // IS NULL` covers the predicate AND the aggregated column, which is what makes the scan
    // index-only. `devices_user_active_idx` covers the predicate alone and would need the
    // heap.
    expect($plan)->toContain('devices_user_listing_idx')
        ->and($plan)->toContain('Index Only Scan');
});

it('adds no broadcast event to the server-to-client vocabulary', function () {
    $files = glob(app_path('Events/*.php')) ?: [];

    $names = array_map(static fn (string $path): string => basename($path, '.php'), $files);
    sort($names);

    // The classes that exist, named rather than counted, so a new one fails here with its own
    // name in the diff. `FrameType.KNOWN` on the client restates the same set by hand and
    // discards an unlisted frame SILENTLY, on the one path no unit test drives -- which is why
    // the fence is on this side too.
    expect($names)->toBe([
        'CallSignal',
        'ConnectionRevoked',
        'ConversationChanged',
        'DeliveredUpdated',
        'MessageCreated',
        'MessageDeleted',
        'MessageEdited',
        'PinChanged',
        'PollChanged',
        'ReactionChanged',
        'ReadUpdated',
        'TicksUpdated',
        'TypingChanged',
    ]);

    foreach ($files as $path) {
        $content = strtolower((string) file_get_contents($path));

        $withoutChannelUsage = str_replace(['presencechannel', 'presence-'], '', $content);

        expect($withoutChannelUsage)->not->toContain('presence');
    }
});
