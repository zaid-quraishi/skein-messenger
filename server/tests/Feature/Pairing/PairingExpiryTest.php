<?php

declare(strict_types=1);

use App\Actions\Pairing\PrunePairings;
use App\Events\ConnectionRevoked;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;

it('refuses to confirm an expired code and creates no device', function () {
    ['token' => $phone] = signIn();

    $session = pairingOpen()->assertOk()->json();

    DB::table('pairing_codes')->update(['expires_at' => justExpired()]);

    pairingConfirm($phone, $session['code'])
        ->assertStatus(404)
        ->assertJsonPath('error.code', 'not_found');

    expect(DB::table('devices')->where('platform', 'web')->count())->toBe(0)
        ->and(DB::table('pairing_codes')->whereNotNull('confirmed_at')->count())->toBe(0);
});

it('collects nothing with an expired secret, confirmed or not', function () {
    ['token' => $phone] = signIn();

    // Never confirmed.
    $waiting = pairingOpen()->assertOk()->json();
    DB::table('pairing_codes')->update(['expires_at' => justExpired()]);
    pairingCollect($waiting['secret'])->assertStatus(404)->assertJsonPath('error.code', 'not_found');
    DB::table('pairing_codes')->delete();

    // Confirmed, then expired before the browser came back for it.
    $confirmed = pairingOpen()->assertOk()->json();
    pairingConfirm($phone, $confirmed['code'])->assertNoContent();
    DB::table('pairing_codes')->update(['expires_at' => justExpired()]);

    pairingCollect($confirmed['secret'])->assertStatus(404)->assertJsonPath('error.code', 'not_found');

    expect(DB::table('personal_access_tokens')
        ->whereIn('device_id', DB::table('devices')->where('platform', 'web')->pluck('id'))
        ->count())->toBe(0);
});

it('revokes a confirmed but uncollected device when the pruner runs', function () {
    ['token' => $phone] = signIn();

    $session = pairingOpen()->assertOk()->json();
    pairingConfirm($phone, $session['code'])->assertNoContent();

    $deviceId = (int) DB::table('devices')->where('platform', 'web')->value('id');

    // Visible to its owner, and revocable by them, for as long as it lives.
    $this->withToken($phone)->getJson('/api/v1/devices')
        ->assertOk()
        ->assertJsonFragment(['id' => $deviceId]);

    DB::table('pairing_codes')->update(['expires_at' => justExpired()]);

    Event::fake([ConnectionRevoked::class]);

    $counts = app(PrunePairings::class)->handle();

    expect($counts)->toBe(['revoked' => 1, 'deleted' => 1]);

    $device = DB::table('devices')->where('id', $deviceId)->first();

    // The SHIPPED revocation, in all of its observable parts.
    expect($device->revoked_at)->not->toBeNull()
        ->and($device->push_token)->toBeNull()
        ->and(DB::table('personal_access_tokens')->where('device_id', $deviceId)->count())->toBe(0)
        ->and(DB::table('pairing_codes')->count())->toBe(0);

    // Both channel names -- see `PairedDeviceTest`'s identical assertion for why.
    Event::assertDispatched(
        ConnectionRevoked::class,
        fn (ConnectionRevoked $event) => $event->deviceId === $deviceId
            && $event->broadcastAs() === 'conn.close'
            && array_map(fn ($c) => (string) $c, $event->broadcastOn()) === [
                'private-device.'.$deviceId,
                'presence-device.'.$deviceId,
            ],
    );

    // It is gone from the listing, and no credential can be issued for it now.
    $this->withToken($phone)->getJson('/api/v1/devices')
        ->assertOk()
        ->assertJsonMissing(['id' => $deviceId]);

    pairingCollect($session['secret'])->assertStatus(404);
});

it('leaves a live session and a collected one alone, and re-revokes nothing', function () {
    ['token' => $phone] = signIn();

    // Live and unconfirmed.
    $live = pairingOpen()->assertOk()->json();

    // Collected, and expired -- the row goes, the device stays.
    $spent = pairingOpen()->assertOk()->json();
    pairingConfirm($phone, $spent['code'])->assertNoContent();
    $collected = pairingCollect($spent['secret'])->assertOk()->json();

    DB::table('pairing_codes')->whereNotNull('consumed_at')->update(['expires_at' => justExpired()]);

    Event::fake([ConnectionRevoked::class]);

    expect(app(PrunePairings::class)->handle())->toBe(['revoked' => 0, 'deleted' => 1]);

    Event::assertNotDispatched(ConnectionRevoked::class);

    // The collected session's device is untouched and its credential still works.
    $this->withToken($collected['token'])->getJson('/api/v1/devices')->assertOk();

    // The live session is untouched and still collectable.
    pairingCollect($live['secret'])->assertOk()->assertJsonPath('status', 'pending');
});
