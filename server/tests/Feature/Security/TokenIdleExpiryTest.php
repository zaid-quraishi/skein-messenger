<?php

declare(strict_types=1);

use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\DB;

it('refuses a token whose device has been idle past the limit', function () {
    ['token' => $token, 'device_id' => $deviceId] = signIn('ravi@example.com', 'ravi_k');
    $days = (int) config('skein.auth.token_idle_days');

    expect($days)->toBeGreaterThanOrEqual(90);

    DB::table('devices')->where('id', $deviceId)->update(['last_seen_at' => now()->subDays($days)->subHour()]);

    $this->withToken($token)->getJson('/api/v1/devices')->assertStatus(401);
});

it('keeps a token whose device was seen inside the limit, and slides it forward', function () {
    ['token' => $token, 'device_id' => $deviceId] = signIn('ravi@example.com', 'ravi_k');
    $days = (int) config('skein.auth.token_idle_days');

    DB::table('devices')->where('id', $deviceId)->update(['last_seen_at' => now()->subDays($days - 1)]);
    // TouchDeviceLastSeen writes at most once per heartbeat interval; sign-in just used this
    // device's slot.
    Cache::flush();

    $this->withToken($token)->getJson('/api/v1/devices')->assertOk();

    // The request itself counted as being seen.
    expect(strtotime((string) DB::table('devices')->where('id', $deviceId)->value('last_seen_at')))
        ->toBeGreaterThan(now()->subMinute()->getTimestamp());
});
