<?php

declare(strict_types=1);

use App\Events\ConnectionRevoked;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;

it('produces a record with the same fields a verification produces', function () {
    ['token' => $phone, 'device_id' => $androidId, 'user' => $user] = signIn();

    ['device_id' => $webId] = signInWeb($phone);

    $android = (array) DB::table('devices')->where('id', $androidId)->first();
    $web = (array) DB::table('devices')->where('id', $webId)->first();

    // The same column set, and no column that says how either came to exist.
    expect(array_keys($web))->toBe(array_keys($android))
        ->and($web['platform'])->toBe('web')
        ->and($android['platform'])->toBe('android')
        ->and($web['user_id'])->toBe($android['user_id'])
        ->and((int) $web['user_id'])->toBe((int) $user->id)
        ->and($web['revoked_at'])->toBeNull()
        ->and($web['push_token'])->toBeNull()
        ->and($web['socket_connected_at'])->toBeNull();

    // On creation, last-seen equals creation -- the shape `RegisterDevice` produces, produced
    // by the other cause too.
    expect(CarbonImmutable::parse($web['last_seen_at'])->equalTo(CarbonImmutable::parse($web['created_at'])))
        ->toBeTrue();
});

it('appears in its owner listing and nowhere else', function () {
    ['token' => $phone] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $stranger] = signIn('asha@example.com', 'asha');

    ['device_id' => $webId] = signInWeb($phone);

    $this->withToken($phone)->getJson('/api/v1/devices')
        ->assertOk()
        ->assertJsonFragment(['id' => $webId, 'platform' => 'web', 'name' => 'Chrome on Windows']);

    $this->withToken($stranger)->getJson('/api/v1/devices')
        ->assertOk()
        ->assertJsonMissing(['id' => $webId]);

    // The listing is an allow-list, so a paired device leaks no more than any other one.
    $body = $this->withToken($phone)->getJson('/api/v1/devices')->getContent();

    expect($body)->not->toContain('push_token')
        ->and($body)->not->toContain('token"');
});

it('is revoked by exactly the behaviour that revokes an android device', function () {
    ['token' => $phone] = signIn();

    ['token' => $web, 'device_id' => $webId] = signInWeb($phone);

    // The paired credential works right up to the revocation.
    $this->withToken($web)->getJson('/api/v1/devices')->assertOk();

    Event::fake([ConnectionRevoked::class]);

    $this->withToken($phone)->deleteJson("/api/v1/devices/{$webId}")->assertNoContent();

    $device = DB::table('devices')->where('id', $webId)->first();

    expect($device->revoked_at)->not->toBeNull()
        ->and($device->push_token)->toBeNull()
        ->and(DB::table('personal_access_tokens')->where('device_id', $webId)->count())->toBe(0);

    Event::assertDispatched(
        ConnectionRevoked::class,
        fn (ConnectionRevoked $event) => $event->deviceId === $webId
            && $event->broadcastAs() === 'conn.close'
            && array_map(fn ($c) => (string) $c, $event->broadcastOn()) === [
                'private-device.'.$webId,
                'presence-device.'.$webId,
            ],
    );

    // And the credential is dead on the next request, not merely marked.
    $this->withToken($web)->getJson('/api/v1/devices')
        ->assertStatus(401)
        ->assertJsonPath('error.code', 'unauthenticated');
});

it('tracks last-seen and heartbeats identically to an android device', function () {
    ['token' => $phone] = signIn();

    ['token' => $web, 'device_id' => $webId] = signInWeb($phone);

    DB::table('devices')->where('id', $webId)->update(['last_seen_at' => now()->subDay()]);

    $this->withToken($web)->postJson('/api/v1/heartbeat')->assertNoContent();

    $seen = CarbonImmutable::parse(DB::table('devices')->where('id', $webId)->value('last_seen_at'));

    expect($seen->greaterThan(now()->subMinute()))->toBeTrue();
});

/**
 * A paired device may register a push token like any other -- the `web` platform does not make
 * one impossible, it makes one OPTIONAL.
 */
it('permits a null push token and does not forbid a stored one', function () {
    ['token' => $phone] = signIn();

    ['token' => $web, 'device_id' => $webId] = signInWeb($phone);

    expect(DB::table('devices')->where('id', $webId)->value('push_token'))->toBeNull();

    $this->withToken($web)->putJson('/api/v1/devices/me/push-token', ['push_token' => 'fcm-web-token'])
        ->assertNoContent();

    expect(DB::table('devices')->where('id', $webId)->value('push_token'))->toBe('fcm-web-token');
});
