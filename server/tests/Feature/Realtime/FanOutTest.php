<?php

declare(strict_types=1);

use App\Events\MessageCreated;
use App\Jobs\FanOutMessage;
use App\Jobs\SendPushNotification;
use App\Models\Device;
use App\Support\Presence;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;
use Illuminate\Support\Facades\Queue;

// recordBroadcasts() lives in tests/Pest.php -- GroupFanOutTest needs it too, and a helper
// declared in a test file is only visible to files loaded into the same process, which is
// every file serially and an arbitrary subset under --parallel.

/** Makes a device look connected and recently heard from. */
function markLive(int $deviceId, bool $live = true): void
{
    DB::update(
        'UPDATE devices SET socket_connected_at = :at, last_seen_at = now() WHERE id = :id',
        ['at' => $live ? now()->toDateTimeString() : null, 'id' => $deviceId],
    );
}

it('queues a fan-out job when a send commits, and none when it does not', function () {
    Queue::fake([FanOutMessage::class]);

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    send($ravi, $cid, 'hey')->assertStatus(201);
    Queue::assertPushed(FanOutMessage::class, 1);

    send($ravi, 999999, 'hey')->assertStatus(404);
    Queue::assertPushed(FanOutMessage::class, 1);
});

it('broadcasts msg.new to every participant including the sender', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $recorder = recordBroadcasts();

    // The queue runs synchronously here, so the send itself drives fan-out.
    send($ravi, $cid, 'hey')->assertStatus(201);

    expect($recorder->sent)->toHaveCount(1);

    ['channels' => $channels, 'event' => $event, 'payload' => $payload] = $recorder->sent[0];

    expect($event)->toBe('msg.new')
        ->and($channels)->toContain('private-user.'.$raviId)
        ->and($channels)->toContain('private-user.'.$ashaId)
        ->and($payload['v'])->toBe(1)
        ->and($payload['t'])->toBe('msg.new')
        ->and($payload['cid'])->toBe((string) $cid)
        ->and($payload)->not->toHaveKey('id')
        // client_id and rev are both load-bearing on this frame.
        ->and($payload['d']['client_id'])->not->toBeNull()
        ->and($payload['d']['rev'])->toBe(1)
        ->and($payload['d']['body'])->toBe('hey');
});

it('queues no push for a recipient whose device holds a live socket', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $ashaDevice = (int) DB::table('devices')
        ->whereIn('user_id', DB::table('users')->where('username', 'asha')->pluck('id'))
        ->value('id');

    DB::update('UPDATE devices SET push_token = :t WHERE id = :id', ['t' => 'fcm-asha', 'id' => $ashaDevice]);
    markLive($ashaDevice);

    Queue::fake([SendPushNotification::class]);

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');
    (new FanOutMessage($id, $cid))->handle();

    Queue::assertNothingPushed();
    expect($asha)->toBeString();
});

it('queues a push for a recipient with no live socket and a token', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $ashaDevice = (int) DB::table('devices')
        ->whereIn('user_id', DB::table('users')->where('username', 'asha')->pluck('id'))
        ->value('id');

    DB::update('UPDATE devices SET push_token = :t WHERE id = :id', ['t' => 'fcm-asha', 'id' => $ashaDevice]);
    markLive($ashaDevice, live: false);

    Queue::fake([SendPushNotification::class]);

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');
    (new FanOutMessage($id, $cid))->handle();

    Queue::assertPushed(SendPushNotification::class, fn (SendPushNotification $job) => $job->deviceId === $ashaDevice
        && $job->conversationId === $cid
        && $job->queue === 'push');
});

it('never pushes to the sending device, a token-less device, or a stale-but-connected one', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $senderDevice = (int) DB::table('devices')->where('user_id', $raviId)->value('id');
    DB::update('UPDATE devices SET push_token = :t WHERE id = :id', ['t' => 'fcm-sender', 'id' => $senderDevice]);
    markLive($senderDevice, live: false);

    $ashaDevice = (int) DB::table('devices')
        ->whereIn('user_id', DB::table('users')->where('username', 'asha')->pluck('id'))
        ->value('id');
    // No push token at all.
    markLive($ashaDevice, live: false);

    Queue::fake([SendPushNotification::class]);

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');
    (new FanOutMessage($id, $cid))->handle();

    Queue::assertNothingPushed();
});

it('treats a connected device that has gone quiet as not live', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $ashaDevice = (int) DB::table('devices')
        ->whereIn('user_id', DB::table('users')->where('username', 'asha')->pluck('id'))
        ->value('id');

    // Reverb died without firing channel_vacated: still "connected", but nothing has refreshed
    // last_seen_at for four heartbeat intervals.
    DB::update(
        'UPDATE devices SET push_token = :t, socket_connected_at = now(), last_seen_at = :seen WHERE id = :id',
        ['t' => 'fcm-asha', 'seen' => now()->subSeconds(4 * 60)->toDateTimeString(), 'id' => $ashaDevice],
    );

    expect(Presence::isLive(Device::query()->findOrFail($ashaDevice)))->toBeFalse();

    Queue::fake([SendPushNotification::class]);

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');
    (new FanOutMessage($id, $cid))->handle();

    Queue::assertPushed(SendPushNotification::class, 1);
});

it('reads the participant set once, when the job runs, and lets it drive both decisions', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $ashaDevice = (int) DB::table('devices')->where('user_id', $ashaId)->value('id');
    DB::update('UPDATE devices SET push_token = :t WHERE id = :id', ['t' => 'fcm-asha', 'id' => $ashaDevice]);
    markLive($ashaDevice, live: false);

    Queue::fake([FanOutMessage::class, SendPushNotification::class]);

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');

    // Asha stops being a participant between the send committing and the job running -- a
    // normal event in a group, not a rare one.
    DB::update(
        'UPDATE participants SET left_at = now() WHERE conversation_id = :cid AND user_id = :uid',
        ['cid' => $cid, 'uid' => $ashaId],
    );

    $recorder = recordBroadcasts();
    (new FanOutMessage($id, $cid))->handle();

    // The snapshot is taken at job execution, and the SAME set decides both: no socket frame
    // and no push job, rather than one of the two leaking through.
    expect($recorder->sent)->toHaveCount(1)
        ->and($recorder->sent[0]['channels'])->toBe(['private-user.'.$raviId]);

    Queue::assertNotPushed(SendPushNotification::class);
});

it('never touches Reverb or FCM synchronously on the send request path', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    // With no queue worker at all, a send still commits and acks.
    Queue::fake();

    $response = send($ravi, $cid, 'hey')->assertStatus(201);

    expect($response->json('d.seq'))->toBe(1)
        ->and((int) DB::table('conversations')->find($cid)->last_seq)->toBe(1);

    // MessageCreated is queued work, not synchronous work.
    Queue::assertPushed(FanOutMessage::class);
});

it('dispatches nothing at all when the transaction rolls back', function () {
    ['ravi' => $ravi] = pair();

    Event::fake([MessageCreated::class]);

    send($ravi, 999999, 'hey')->assertStatus(404);

    Event::assertNotDispatched(MessageCreated::class);
});

it('addresses no frame to a deleted recipient when the fan-out job runs after the deletion', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    // The message is accepted into the existing DM, but the fan-out JOB is what turns that into
    // a socket frame -- and it runs after the deletion here, which is the ordering the finding
    // is about: nothing this job builds may still address the tombstone.
    Queue::fake([FanOutMessage::class]);
    $id = (int) send($ravi, $cid, 'hey')->assertStatus(201)->json('d.message_id');

    test()->withToken($asha)->deleteJson('/api/v1/users/me', ['confirm' => 'asha'])->assertNoContent();

    $recorder = recordBroadcasts();
    (new FanOutMessage($id, $cid))->handle();

    expect($recorder->sent)->toHaveCount(1);
    $channels = $recorder->sent[0]['channels'];

    foreach ($channels as $channel) {
        expect($channel)->not->toContain('user.'.$ashaId);
    }

    expect($channels)->toContain('private-user.'.$raviId);
});
