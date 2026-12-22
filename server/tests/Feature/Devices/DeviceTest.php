<?php

declare(strict_types=1);

use App\Jobs\PruneAuthArtifacts;
use App\Models\Device;
use App\Models\User;
use Illuminate\Support\Facades\DB;

it('lists only the acting user non-revoked devices, newest seen first, with one flagged current', function () {
    ['token' => $token, 'device_id' => $first] = signIn('ravi@example.com', 'ravi_k', 'Pixel 8');

    // A second device for the same user, seen more recently.
    $second = issueCode('ravi@example.com');
    $secondId = (int) $this->postJson('/api/v1/auth/verify', [
        'email' => 'ravi@example.com', 'code' => $second,
        'device' => ['name' => 'Tablet', 'platform' => 'android'],
    ])->assertOk()->json('device.id');

    // Someone else's device must never appear.
    signIn('asha@example.com', 'asha', 'Asha Phone');

    // Eloquent stores second-precision timestamps, so both devices land in the same second and
    // the ORDER BY has nothing to sort on. Separate them explicitly: the assertion is about
    // the ordering rule, not the clock. The gap is an hour in each direction so the ordering
    // holds whether or not TouchDeviceLastSeen fires on the listing request itself.
    DB::table('devices')->where('id', $first)->update(['last_seen_at' => now()->subHour()]);
    DB::table('devices')->where('id', $secondId)->update(['last_seen_at' => now()->addHour()]);

    $response = $this->withToken($token)->getJson('/api/v1/devices')->assertOk();

    $devices = $response->json('devices');

    expect($devices)->toHaveCount(2)
        ->and(array_column($devices, 'id'))->toBe([$secondId, $first])
        ->and(array_column($devices, 'current'))->toBe([false, true]);

    foreach ($devices as $device) {
        expect($device)->not->toHaveKey('push_token')
            ->and($device)->not->toHaveKey('token');
    }

    expect($response->getContent())->not->toContain($token);
});

it('revokes a device idempotently and 404s for a device the user does not own', function () {
    ['token' => $token] = signIn('ravi@example.com', 'ravi_k');
    ['device_id' => $foreign] = signIn('asha@example.com', 'asha');

    $code = issueCode('ravi@example.com');
    $target = (int) $this->postJson('/api/v1/auth/verify', [
        'email' => 'ravi@example.com', 'code' => $code,
        'device' => ['name' => 'Old Phone', 'platform' => 'android', 'push_token' => 'fcm-old'],
    ])->assertOk()->json('device.id');

    $this->withToken($token)->deleteJson("/api/v1/devices/{$target}")->assertNoContent();

    $device = Device::query()->findOrFail($target);
    $revokedAt = $device->revoked_at;

    expect($revokedAt)->not->toBeNull()
        ->and($device->push_token)->toBeNull()
        ->and(DB::table('personal_access_tokens')->where('device_id', $target)->count())->toBe(0);

    // Repeat: still 204, original timestamp preserved.
    $this->withToken($token)->deleteJson("/api/v1/devices/{$target}")->assertNoContent();
    expect(Device::query()->findOrFail($target)->revoked_at->equalTo($revokedAt))->toBeTrue();

    // Someone else's device, and a nonexistent one, fail identically.
    $this->withToken($token)->deleteJson("/api/v1/devices/{$foreign}")
        ->assertStatus(404)->assertJsonPath('error.code', 'not_found');
    $this->withToken($token)->deleteJson('/api/v1/devices/999999')
        ->assertStatus(404)->assertJsonPath('error.code', 'not_found');
});

it('kills the credential of the revoked device, including the current one', function () {
    ['token' => $token, 'device_id' => $deviceId] = signIn('ravi@example.com', 'ravi_k');

    $this->withToken($token)->deleteJson("/api/v1/devices/{$deviceId}")->assertNoContent();

    $this->withToken($token)->getJson('/api/v1/devices')
        ->assertStatus(401)
        ->assertJsonPath('error.code', 'unauthenticated');
});

it('registers, rotates and clears the calling device push token', function () {
    ['token' => $token, 'device_id' => $deviceId] = signIn('ravi@example.com', 'ravi_k');

    $this->withToken($token)->putJson('/api/v1/devices/me/push-token', ['push_token' => 'fcm-1'])
        ->assertNoContent();
    expect(Device::query()->findOrFail($deviceId)->push_token)->toBe('fcm-1');

    $this->withToken($token)->putJson('/api/v1/devices/me/push-token', ['push_token' => null])
        ->assertNoContent();
    expect(Device::query()->findOrFail($deviceId)->push_token)->toBeNull();
});

it('steals a reissued token from the stale holder instead of colliding', function () {
    ['token' => $tokenA, 'device_id' => $deviceA] = signIn('ravi@example.com', 'ravi_k');

    $code = issueCode('ravi@example.com');
    $deviceB = (int) $this->postJson('/api/v1/auth/verify', [
        'email' => 'ravi@example.com', 'code' => $code,
        'device' => ['name' => 'New Phone', 'platform' => 'android'],
    ])->assertOk()->json('device.id');

    $tokenB = (string) $this->postJson('/api/v1/auth/verify', [
        'email' => 'ravi@example.com', 'code' => issueCode('ravi@example.com'),
        'device' => ['name' => 'Third', 'platform' => 'android'],
    ])->assertOk()->json('token');

    $this->withToken($tokenA)->putJson('/api/v1/devices/me/push-token', ['push_token' => 'fcm-shared'])
        ->assertNoContent();

    // The newest registrant of the same token wins; the stale holder loses it.
    $this->withToken($tokenB)->putJson('/api/v1/devices/me/push-token', ['push_token' => 'fcm-shared'])
        ->assertNoContent();

    expect(Device::query()->findOrFail($deviceA)->push_token)->toBeNull()
        ->and(Device::query()->where('push_token', 'fcm-shared')->count())->toBe(1)
        ->and($deviceB)->toBeGreaterThan(0);
});

it('answers 204 to a heartbeat and refreshes last_seen_at without moving it backwards', function () {
    ['token' => $token, 'device_id' => $deviceId] = signIn('ravi@example.com', 'ravi_k');

    $future = now()->addHour();
    DB::table('devices')->where('id', $deviceId)->update(['last_seen_at' => $future]);
    cache()->forget('dev-seen:'.$deviceId);

    $this->withToken($token)->postJson('/api/v1/heartbeat')->assertNoContent();

    expect(Device::query()->findOrFail($deviceId)->last_seen_at->timestamp)
        ->toBe($future->timestamp);
});

it('freezes last_seen_at at revocation', function () {
    ['token' => $token, 'device_id' => $deviceId] = signIn('ravi@example.com', 'ravi_k');

    $this->withToken($token)->deleteJson("/api/v1/devices/{$deviceId}")->assertNoContent();

    $frozen = Device::query()->findOrFail($deviceId)->last_seen_at;

    // A revoked credential authenticates nothing, so nothing can refresh it.
    $this->withToken($token)->postJson('/api/v1/heartbeat')->assertStatus(401);

    expect(Device::query()->findOrFail($deviceId)->last_seen_at->equalTo($frozen))->toBeTrue();
});

it('refuses every authenticated device route to a provisional credential', function () {
    ['token' => $token, 'device_id' => $deviceId] = signIn('new@example.com', username: null);

    $this->withToken($token)->getJson('/api/v1/devices')->assertStatus(403);
    $this->withToken($token)->postJson('/api/v1/heartbeat')->assertStatus(403);
    $this->withToken($token)->putJson('/api/v1/devices/me/push-token', ['push_token' => 'x'])->assertStatus(403);
    $this->withToken($token)->deleteJson("/api/v1/devices/{$deviceId}")->assertStatus(403);
});

it('prunes provisional accounts, spent codes and aged audit rows', function () {
    signIn('ravi@example.com', 'ravi_k');
    ['user' => $stale] = signIn('stale@example.com', username: null);

    DB::table('users')->where('id', $stale->id)->update(['created_at' => now()->subDays(31)]);

    // A consumed code, an expired one, and a live lockout that must survive.
    DB::table('auth_codes')->insert([
        ['email' => 'consumed@example.com', 'consumed_at' => now()->subDay(), 'expires_at' => now()->addMinute(), 'locked_until' => null],
        ['email' => 'expired@example.com', 'consumed_at' => null, 'expires_at' => now()->subDay(), 'locked_until' => null],
        ['email' => 'locked@example.com', 'consumed_at' => null, 'expires_at' => now()->subDay(), 'locked_until' => now()->addMinutes(10)],
    ]);

    DB::table('auth_events')->insert([
        'email' => 'old@example.com', 'ip' => '10.0.0.1', 'outcome' => 'verify_failed',
        'created_at' => now()->subDays(181),
    ]);

    (new PruneAuthArtifacts)->handle();

    expect(User::query()->where('email', 'stale@example.com')->exists())->toBeFalse()
        ->and(User::query()->where('email', 'ravi@example.com')->exists())->toBeTrue()
        ->and(DB::table('auth_codes')->where('email', 'consumed@example.com')->exists())->toBeFalse()
        ->and(DB::table('auth_codes')->where('email', 'expired@example.com')->exists())->toBeFalse()
        ->and(DB::table('auth_codes')->where('email', 'locked@example.com')->exists())->toBeTrue()
        ->and(DB::table('auth_events')->where('email', 'old@example.com')->exists())->toBeFalse();
});
