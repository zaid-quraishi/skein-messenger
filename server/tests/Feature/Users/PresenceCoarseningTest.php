<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;

/*
 * Minute-flooring looks like formatting and is a security control. `TouchDeviceLastSeen`
 * refreshes `devices.last_seen_at` on every authenticated request, throttled but unrounded --
 * so a raw instant is not "when they were last around", it is WHEN their APPLICATION last SPOKE
 * to the SERVER. Polled once a minute by a correspondent, an uncoarsened value reconstructs a
 * session log with second-level precision. That is a finer disclosure than a user consents to
 * by leaving presence visible.
 */

/** Sub-minute, sub-second, and one microsecond short of the next minute. */
const PRESENCE_FIXTURE_INSTANT = '2026-01-02 03:04:59.999999+00';

function presenceStoredLastSeen(int $userId): string
{
    return (string) DB::selectOne(
        'SELECT MAX(last_seen_at) AS seen FROM devices WHERE user_id = :id',
        ['id' => $userId],
    )->seen;
}

it('floors a returned instant to the minute, and floors rather than rounds', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $peer = presencePeer($ravi, 'peer@example.com', 'peer_one');

    presenceAgeDevices($peer['id'], "CAST('".PRESENCE_FIXTURE_INSTANT."' AS timestamptz)");

    $presence = presenceOf($ravi, $peer['id']);

    expect($presence['state'])->toBe('last_seen')
        // The whole value, not a prefix: 03:04 and not 03:05, so rounding is excluded as well
        // as sub-minute precision.
        ->and($presence['last_seen_at'])->toBe('2026-01-02T03:04:00.000Z')
        // Stated twice on purpose -- the second form is what a later reader greps for when
        // they wonder whether seconds ever survive.
        ->and($presence['last_seen_at'])->toEndWith(':00.000Z');
});

it('returns no instant at all while the target is present', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $peer = presencePeer($ravi, 'peer@example.com', 'peer_one');

    // The key is ABSENT rather than present-and-null, which is also what keeps the six refusal
    // bodies identical -- a nullable field would be a second thing that has to stay the same
    // across all of them.
    presenceApi($ravi, $peer['id'])
        ->assertOk()
        ->assertExactJson(['presence' => ['state' => 'online']]);

    expect(presenceOf($ravi, $peer['id']))->not->toHaveKey('last_seen_at');
});

it('leaves the stored timestamp at full precision after the read', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $peer = presencePeer($ravi, 'peer@example.com', 'peer_one');

    presenceAgeDevices($peer['id'], "CAST('".PRESENCE_FIXTURE_INSTANT."' AS timestamptz)");

    $before = presenceStoredLastSeen($peer['id']);

    presenceOf($ravi, $peer['id']);

    // THE COLUMN IS UNTOUCHED. `Presence::isLive()` and the fan-out that routes every push
    // read this exact value, so a coarsening applied to the store rather than to the wire
    // would move a liveness boundary by up to 59 seconds on the hottest path in the product.
    expect(presenceStoredLastSeen($peer['id']))->toBe($before)
        ->and($before)->toContain('59.999999');
});
