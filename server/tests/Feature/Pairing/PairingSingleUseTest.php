<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;

it('refuses a second confirmation of a confirmed pairing and creates no second device', function () {
    ['token' => $phone, 'user' => $user] = signIn();

    $session = pairingOpen()->assertOk()->json();

    pairingConfirm($phone, $session['code'])->assertNoContent();

    $first = DB::table('devices')->where('user_id', $user->id)->where('platform', 'web')->value('id');

    pairingConfirm($phone, $session['code'])
        ->assertStatus(404)
        ->assertJsonPath('error.code', 'not_found');

    $web = DB::table('devices')->where('user_id', $user->id)->where('platform', 'web')->get();

    expect($web)->toHaveCount(1)
        ->and((int) $web->first()->id)->toBe((int) $first);
});

it('refuses a second collection of a collected credential', function () {
    ['token' => $phone] = signIn();

    $session = pairingOpen()->assertOk()->json();
    pairingConfirm($phone, $session['code'])->assertNoContent();

    $first = pairingCollect($session['secret'])->assertOk()->json();

    pairingCollect($session['secret'])
        ->assertStatus(404)
        ->assertJsonPath('error.code', 'not_found')
        ->assertJsonMissingPath('token');

    // Exactly one credential exists for that device -- the one that was returned, still
    // working.
    expect(DB::table('personal_access_tokens')->where('device_id', $first['device']['id'])->count())->toBe(1);

    $this->withToken($first['token'])->getJson('/api/v1/devices')->assertOk();
});

/**
 * The device row and the consumed session are one atomic act in each direction: a confirmation
 * that fails leaves NO device behind, not a device plus an unconfirmed session.
 */
it('leaves no partial state behind a refused confirmation', function () {
    ['token' => $phone, 'user' => $user] = signIn();

    $session = pairingOpen()->assertOk()->json();

    // Kill the session under the confirmation, so the guarded UPDATE matches nothing after the
    // request has already begun.
    DB::table('pairing_codes')->update(['expires_at' => now()->subMinute()]);

    pairingConfirm($phone, $session['code'])->assertStatus(404);

    expect(DB::table('devices')->where('user_id', $user->id)->where('platform', 'web')->count())->toBe(0)
        ->and(DB::table('pairing_codes')->whereNotNull('confirmed_at')->count())->toBe(0);
});

/**
 * A revoked device collects nothing. The session appears in the owner's device list from the
 * moment it is confirmed and is revocable there throughout, and revoking it has to mean the
 * browser never gets a credential -- not that it gets one and loses it a moment later.
 */
it('collects nothing for a device the owner revoked before collection', function () {
    ['token' => $phone] = signIn();

    $session = pairingOpen()->assertOk()->json();
    pairingConfirm($phone, $session['code'])->assertNoContent();

    $deviceId = (int) DB::table('devices')->where('platform', 'web')->value('id');

    // The owner sees it and revokes it, from the list they confirmed it into.
    $this->withToken($phone)->getJson('/api/v1/devices')
        ->assertOk()
        ->assertJsonFragment(['id' => $deviceId, 'platform' => 'web']);

    $this->withToken($phone)->deleteJson("/api/v1/devices/{$deviceId}")->assertNoContent();

    pairingCollect($session['secret'])->assertStatus(404)->assertJsonPath('error.code', 'not_found');

    expect(DB::table('personal_access_tokens')->where('device_id', $deviceId)->count())->toBe(0);
});
