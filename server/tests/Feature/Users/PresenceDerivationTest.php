<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;

/*
 * Presence is `MAX(last_seen_at)` over a user's NON-REVOKED devices, thresholded by the
 * predicate that already ships.
 */

/** The window `Presence::staleBefore()` derives, from the same two keys it reads. */
function presenceLivenessWindow(): int
{
    return (int) config('skein.presence.liveness_multiplier')
        * (int) config('skein.presence.heartbeat_interval');
}

it('answers from the newest device, and from the next one after that is revoked', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $peer = presencePeer($ravi, 'peer@example.com', 'peer_one');

    // A second session for the same user -- a real second device row, obtained the way a user
    // gets one, by signing in again. `null` skips profile completion, which is callable
    // exactly once per account.
    $second = (int) signIn('peer@example.com', null, 'Pixel Tablet')['device_id'];

    presenceAgeDevices($peer['id'], "CAST('2026-01-02 03:04:00+00' AS timestamptz)", $peer['device_id']);
    presenceAgeDevices($peer['id'], "CAST('2026-05-06 07:08:00+00' AS timestamptz)", $second);

    // The NEWER of the two, not the first, not the last registered.
    expect(presenceOf($ravi, $peer['id']))
        ->toBe(['state' => 'last_seen', 'last_seen_at' => '2026-05-06T07:08:00.000Z']);

    DB::update('UPDATE devices SET revoked_at = now() WHERE id = :id', ['id' => $second]);

    // The remaining one, and the revoked device's frozen timestamp contributes to neither the
    // instant nor the liveness decision.
    expect(presenceOf($ravi, $peer['id']))
        ->toBe(['state' => 'last_seen', 'last_seen_at' => '2026-01-02T03:04:00.000Z']);
});

it('does not let a revoked device keep its owner looking present', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $peer = presencePeer($ravi, 'peer@example.com', 'peer_one');
    $second = (int) signIn('peer@example.com', null, 'Pixel Tablet')['device_id'];

    // The older device is stale; the newer is fresh and is the only reason this user reads as
    // present at all.
    presenceAgeDevices($peer['id'], "now() - interval '2 hours'", $peer['device_id']);

    expect(presenceOf($ravi, $peer['id']))->toBe(['state' => 'online']);

    DB::update('UPDATE devices SET revoked_at = now() WHERE id = :id', ['id' => $second]);

    expect(presenceOf($ravi, $peer['id'])['state'])->toBe('last_seen');
});

it('gives the unavailable answer for a user with no device the read can see', function (string $how) {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $peer = presencePeer($ravi, 'peer@example.com', 'peer_one');

    expect(presenceOf($ravi, $peer['id']))->toBe(['state' => 'online']);

    // Two spellings of the same state. `devices.last_seen_at` is NOT NULL from the first
    // migration and is written at registration, so "a user whose devices have never been seen"
    // is only reachable as "a user with no device the presence read may consider" -- which is
    // exactly what both of these produce, and what makes them one value rather than two
    // branches.
    $how === 'every device revoked'
        ? DB::update('UPDATE devices SET revoked_at = now() WHERE user_id = :id', ['id' => $peer['id']])
        : DB::delete('DELETE FROM devices WHERE user_id = :id', ['id' => $peer['id']]);

    // Byte-identical to a hidden target: `MAX` over the empty set is NULL, and an aggregate
    // with no GROUP BY returns one row even when every predicate fails, so cause (6) reaches
    // the same VALUE rather than the same branch.
    presenceApi($ravi, $peer['id'])
        ->assertOk()
        ->assertExactJson(['presence' => ['state' => 'unavailable']]);
})->with([
    'every device revoked' => 'every device revoked',
    'no device row at all' => 'no device row at all',
]);

it('places the online boundary exactly where the shipped liveness predicate does', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $inside = presencePeer($ravi, 'inside@example.com', 'inside_one');
    $outside = presencePeer($ravi, 'outside@example.com', 'outside_one');

    // Derived, never written as 180. The 30-second margin absorbs the gap between Postgres's
    // transaction clock -- `RefreshDatabase` wraps the test in one transaction, so `now()` is
    // its start -- and the PHP clock `Presence::staleBefore()` reads, without weakening what
    // is being asserted: that the boundary tracks config rather than a constant in a
    // presenter.
    $window = presenceLivenessWindow();

    presenceAgeDevices($inside['id'], "now() - interval '".($window - 30)." seconds'");
    presenceAgeDevices($outside['id'], "now() - interval '".($window + 30)." seconds'");

    expect($window)->toBe(180)
        ->and(presenceOf($ravi, $inside['id']))->toBe(['state' => 'online'])
        ->and(presenceOf($ravi, $outside['id'])['state'])->toBe('last_seen');
});
