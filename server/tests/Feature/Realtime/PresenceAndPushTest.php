<?php

declare(strict_types=1);

use App\Jobs\SendPushNotification;
use App\Listeners\MarkDeviceSocketConnected;
use App\Listeners\MarkDeviceSocketDisconnected;
use App\Models\Device;
use Illuminate\Contracts\Queue\Job;
use Illuminate\Support\Facades\Broadcast;
use Illuminate\Support\Facades\DB;
use Kreait\Firebase\Contract\Messaging;
use Kreait\Firebase\Exception\Messaging\NotFound;
use Kreait\Firebase\Exception\Messaging\ServerUnavailable;
use Kreait\Firebase\Messaging\Message;
use Laravel\Reverb\Events\ChannelCreated;
use Laravel\Reverb\Events\ChannelRemoved;
use Laravel\Reverb\Protocols\Pusher\Channels\PrivateChannel;
use Laravel\Reverb\Protocols\Pusher\Contracts\ChannelConnectionManager;

// fakeMessaging() lives in tests/Pest.php -- two test files need it now, and a helper declared
// in a test file is only visible to files loaded into the same process, which is every file
// serially and an arbitrary subset under --parallel.

/**
 * The `null` broadcaster authorises everything without running a channel callback, so channel
 * authorisation can only be tested against a real Pusher-protocol broadcaster. Signing needs
 * no live server.
 */
function useRealBroadcaster(): void
{
    config()->set('broadcasting.default', 'reverb');
    Broadcast::forgetDrivers();

    // Channel callbacks are registered on whichever driver was current when
    // routes/channels.php was loaded, so a fresh driver starts with none.
    require base_path('routes/channels.php');
}

function deviceWithToken(string $username, string $token): int
{
    $id = (int) DB::table('devices')
        ->whereIn('user_id', DB::table('users')->where('username', $username)->pluck('id'))
        ->value('id');

    DB::update('UPDATE devices SET push_token = :t WHERE id = :id', ['t' => $token, 'id' => $id]);

    return $id;
}

it('builds a content-free payload that differs only by cid between two messages', function () {
    ['cid' => $cid] = pair();
    $deviceId = deviceWithToken('asha', 'fcm-asha');

    $sent = fakeMessaging();

    (new SendPushNotification($deviceId, $cid))->handle(app(Messaging::class));
    (new SendPushNotification($deviceId, $cid + 1))->handle(app(Messaging::class));

    expect($sent)->toHaveCount(2);

    [$short, $long] = $sent->getArrayCopy();

    expect($short)->not->toHaveKey('notification')
        ->and($short['data'])->toBe(['t' => 'm', 'cid' => (string) $cid])
        ->and($short['android']['priority'])->toBe('HIGH')
        ->and($short['android']['ttl'])->toBe('86400s')
        ->and($short['android']['collapse_key'])->toBe('sync');

    /*
     * One shared collapse key across conversations, never a per-conversation one. FCM keeps
     * only four distinct pending collapse keys per offline device and drops the rest without
     * telling you which, so a per-conversation key silently loses a fifth conversation's
     * wakes. These two pushes are for DIFFERENT conversations and must still share a key.
     */
    expect($long['android']['collapse_key'])->toBe('sync');

    // Byte-identical apart from cid, whatever the message was.
    $normalise = function (array $m) {
        $m['data']['cid'] = 'X';

        return $m;
    };

    expect($normalise($short))->toBe($normalise($long));

    // Nothing that could reveal content or position.
    $raw = json_encode($short);

    foreach (['seq', 'rev', 'message_id', 'sender', 'body', 'preview', 'count', 'title'] as $forbidden) {
        expect($raw)->not->toContain($forbidden);
    }
});

it('discards work queued before a revocation instead of dispatching it', function () {
    ['cid' => $cid] = pair();
    $deviceId = deviceWithToken('asha', 'fcm-asha');

    DB::update('UPDATE devices SET push_token = NULL, revoked_at = now() WHERE id = :id', ['id' => $deviceId]);

    $sent = fakeMessaging();
    (new SendPushNotification($deviceId, $cid))->handle(app(Messaging::class));

    expect($sent->getArrayCopy())->toBe([]);
});

it('clears a dead token without revoking the device or its credential', function () {
    ['cid' => $cid] = pair();
    $deviceId = deviceWithToken('asha', 'fcm-dead');

    $tokensBefore = DB::table('personal_access_tokens')->where('device_id', $deviceId)->count();

    fakeMessaging(new NotFound('token not registered'));
    (new SendPushNotification($deviceId, $cid))->handle(app(Messaging::class));

    $device = Device::query()->findOrFail($deviceId);

    expect($device->push_token)->toBeNull()
        ->and($device->revoked_at)->toBeNull()
        ->and(DB::table('personal_access_tokens')->where('device_id', $deviceId)->count())->toBe($tokensBefore);
});

it('leaves the stored token alone on a transient provider failure', function () {
    ['cid' => $cid] = pair();
    $deviceId = deviceWithToken('asha', 'fcm-alive');

    $job = new SendPushNotification($deviceId, $cid);
    $job->job = Mockery::mock(Job::class)
        ->shouldReceive('release')->once()->getMock()
        ->shouldReceive('attempts')->andReturn(1)->getMock();

    fakeMessaging(new ServerUnavailable('try later'));
    $job->handle(app(Messaging::class));

    expect(Device::query()->findOrFail($deviceId)->push_token)->toBe('fcm-alive');
});

it('collapses a burst into one wake per device per conversation', function () {
    $job = new SendPushNotification(44, 17);

    expect($job->uniqueId())->toBe('push:44:17')
        ->and($job->uniqueFor())->toBe(20)
        ->and($job->queue)->toBe('push');

    expect($job->retryUntil()->getTimestamp())
        ->toBeGreaterThan(now()->addSeconds((int) config('skein.push.retry_window') - 5)->getTimestamp());
});

it('stamps socket presence when a device authorises its own channel and refuses another device channel', function () {
    ['token' => $token, 'device_id' => $deviceId] = signIn('ravi@example.com', 'ravi_k');
    ['device_id' => $otherDevice] = signIn('asha@example.com', 'asha');

    useRealBroadcaster();
    DB::update('UPDATE devices SET socket_connected_at = NULL WHERE id = :id', ['id' => $deviceId]);

    $this->withToken($token)->postJson('/api/v1/broadcasting/auth', [
        'socket_id' => '1234.5678',
        'channel_name' => 'private-device.'.$deviceId,
    ])->assertOk();

    expect(Device::query()->findOrFail($deviceId)->socket_connected_at)->not->toBeNull();

    // Another device's channel, even within the same account, is refused.
    $this->withToken($token)->postJson('/api/v1/broadcasting/auth', [
        'socket_id' => '1234.5678',
        'channel_name' => 'private-device.'.$otherDevice,
    ])->assertForbidden();
});

it('authorises only the caller own user channel', function () {
    ['token' => $token, 'user' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');

    useRealBroadcaster();

    $this->withToken($token)->postJson('/api/v1/broadcasting/auth', [
        'socket_id' => '1234.5678',
        'channel_name' => 'private-user.'.$ravi->id,
    ])->assertOk();

    $this->withToken($token)->postJson('/api/v1/broadcasting/auth', [
        'socket_id' => '1234.5678',
        'channel_name' => 'private-user.'.$asha->id,
    ])->assertForbidden();
});

it('signs in a presence subscription of user.{id} under the composite u{user}:d{device} identity', function () {
    ['token' => $token, 'user' => $ravi, 'device_id' => $deviceId] = signIn('ravi@example.com', 'ravi_k');

    useRealBroadcaster();

    $response = $this->withToken($token)->postJson('/api/v1/broadcasting/auth', [
        'socket_id' => '1234.5678',
        'channel_name' => 'presence-user.'.$ravi->id,
    ])->assertOk();

    $channelData = json_decode((string) $response->json('channel_data'), true);

    expect($channelData['user_id'])->toBe('u'.$ravi->id.':d'.$deviceId);
});

it('signs in a presence subscription of device.{id} under the composite u{user}:d{device} identity', function () {
    ['token' => $token, 'user' => $ravi, 'device_id' => $deviceId] = signIn('ravi@example.com', 'ravi_k');

    useRealBroadcaster();

    $response = $this->withToken($token)->postJson('/api/v1/broadcasting/auth', [
        'socket_id' => '1234.5678',
        'channel_name' => 'presence-device.'.$deviceId,
    ])->assertOk();

    $channelData = json_decode((string) $response->json('channel_data'), true);

    expect($channelData['user_id'])->toBe('u'.$ravi->id.':d'.$deviceId);
});

it('accepts a correctly signed occupancy webhook and refuses an unsigned one', function () {
    ['device_id' => $deviceId] = signIn('ravi@example.com', 'ravi_k');

    $secret = (string) config('reverb.apps.apps.0.secret');
    $key = (string) config('reverb.apps.apps.0.key');

    $body = json_encode(['time_ms' => 1, 'events' => [
        ['name' => 'channel_occupied', 'channel' => 'private-device.'.$deviceId],
    ]]);

    // Unsigned: refused, and nothing changes.
    DB::update('UPDATE devices SET socket_connected_at = NULL WHERE id = :id', ['id' => $deviceId]);

    $this->call('POST', '/webhooks/reverb', [], [], [], [
        'CONTENT_TYPE' => 'application/json',
        'HTTP_X_PUSHER_KEY' => $key,
        'HTTP_X_PUSHER_SIGNATURE' => 'nonsense',
    ], $body)->assertStatus(401);

    expect(Device::query()->findOrFail($deviceId)->socket_connected_at)->toBeNull();

    // Signed over the RAW body: accepted.
    $this->call('POST', '/webhooks/reverb', [], [], [], [
        'CONTENT_TYPE' => 'application/json',
        'HTTP_X_PUSHER_KEY' => $key,
        'HTTP_X_PUSHER_SIGNATURE' => hash_hmac('sha256', $body, $secret),
    ], $body)->assertNoContent();

    expect(Device::query()->findOrFail($deviceId)->socket_connected_at)->not->toBeNull();

    // And the vacate half clears it.
    $vacated = json_encode(['time_ms' => 2, 'events' => [
        ['name' => 'channel_vacated', 'channel' => 'private-device.'.$deviceId],
    ]]);

    $this->call('POST', '/webhooks/reverb', [], [], [], [
        'CONTENT_TYPE' => 'application/json',
        'HTTP_X_PUSHER_KEY' => $key,
        'HTTP_X_PUSHER_SIGNATURE' => hash_hmac('sha256', $vacated, $secret),
    ], $vacated)->assertNoContent();

    expect(Device::query()->findOrFail($deviceId)->socket_connected_at)->toBeNull();
});

/*
 * The in-process path -- the one that actually fires on Reverb v1, which emits no outbound
 * webhooks.
 */
it('tracks socket presence from Reverb channel lifecycle events', function () {
    ['device_id' => $deviceId] = signIn('mira@example.com', 'mira_v');

    DB::update('UPDATE devices SET socket_connected_at = NULL WHERE id = :id', ['id' => $deviceId]);

    // Channel's constructor resolves the connection manager from the container, which only the
    // reverb:start process binds -- the listeners themselves never touch it (they only read
    // name()), so a stub suffices.
    $manager = Mockery::mock(ChannelConnectionManager::class);
    $manager->shouldReceive('for')->andReturnSelf();
    app()->instance(ChannelConnectionManager::class, $manager);

    $channel = new PrivateChannel('private-device.'.$deviceId);

    (new MarkDeviceSocketConnected)->handle(new ChannelCreated($channel));
    expect(Device::query()->findOrFail($deviceId)->socket_connected_at)->not->toBeNull();

    (new MarkDeviceSocketDisconnected)->handle(new ChannelRemoved($channel));
    expect(Device::query()->findOrFail($deviceId)->socket_connected_at)->toBeNull();

    // Non-device channels are ignored: no throw, no presence change.
    $userChannel = new PrivateChannel('private-user.999999');
    (new MarkDeviceSocketConnected)->handle(new ChannelCreated($userChannel));
    expect(Device::query()->findOrFail($deviceId)->socket_connected_at)->toBeNull();
});

it('resets socket presence from the artisan command', function () {
    ['device_id' => $deviceId] = signIn('ravi@example.com', 'ravi_k');

    DB::update('UPDATE devices SET socket_connected_at = now() WHERE id = :id', ['id' => $deviceId]);

    $this->artisan('skein:reset-socket-presence')->assertSuccessful();

    expect(Device::query()->findOrFail($deviceId)->socket_connected_at)->toBeNull();
});
