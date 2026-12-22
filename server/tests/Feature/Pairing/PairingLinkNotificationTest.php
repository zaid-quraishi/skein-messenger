<?php

declare(strict_types=1);

use App\Jobs\SendPushNotification;
use App\Models\Device;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;

it('notifies the account other token-holding devices and nobody else', function () {
    ['token' => $phone, 'device_id' => $phoneId, 'user' => $user] = signIn();

    // A second phone, a revoked one, and a tokenless one -- three shapes that must be treated
    // differently and would all be caught by a naive "everything this user owns".
    $second = (int) Device::factory()->for($user)->create()->id;
    $revoked = (int) Device::factory()->for($user)->revoked()->create()->id;
    $tokenless = (int) Device::factory()->for($user)->withoutPushToken()->create()->id;

    // Somebody else's device, holding a perfectly good token.
    ['user' => $stranger] = signIn('asha@example.com', 'asha');
    $foreign = (int) Device::factory()->for($stranger)->create()->id;

    // `signIn()`'s own device has no push token, so give the confirming phone one: without it,
    // "the confirming device is excluded" would pass for the wrong reason.
    DB::table('devices')->where('id', $phoneId)->update(['push_token' => 'fcm-confirming-phone']);

    $session = pairingOpen()->assertOk()->json();

    Queue::fake([SendPushNotification::class]);

    pairingConfirm($phone, $session['code'])->assertNoContent();

    $linked = (int) DB::table('devices')->where('platform', 'web')->value('id');

    Queue::assertPushed(SendPushNotification::class, 1);

    Queue::assertPushed(
        SendPushNotification::class,
        fn (SendPushNotification $job) => $job->deviceId === $second
            && $job->type === SendPushNotification::TYPE_LINK
            && $job->queue === 'push',
    );

    foreach ([$phoneId, $revoked, $tokenless, $foreign, $linked] as $excluded) {
        Queue::assertNotPushed(
            SendPushNotification::class,
            fn (SendPushNotification $job) => $job->deviceId === $excluded,
        );
    }
});

it('carries no conversation, no content, and nothing that names the new device', function () {
    ['token' => $phone, 'user' => $user] = signIn();

    Device::factory()->for($user)->create();

    $session = pairingOpen('A name that must not travel')->assertOk()->json();

    Queue::fake([SendPushNotification::class]);

    pairingConfirm($phone, $session['code'])->assertNoContent();

    Queue::assertPushed(SendPushNotification::class, function (SendPushNotification $job) {
        expect($job->conversationId)->toBeNull()
            ->and($job->clientId)->toBeNull()
            ->and($job->type)->toBe('l');

        return true;
    });

    // The payload itself, from the job rather than from a guess about it: a single marker and
    // nothing else. Two link wakes are byte-identical.
    $data = (new ReflectionMethod(SendPushNotification::class, 'data'))
        ->invoke(new SendPushNotification(1, null, null, SendPushNotification::TYPE_LINK));

    expect($data)->toBe(['t' => 'l']);
});

it('notifies nobody when the confirmation is refused', function () {
    ['token' => $phone, 'user' => $user] = signIn();

    Device::factory()->for($user)->create();

    $session = pairingOpen()->assertOk()->json();

    DB::table('pairing_codes')->update(['expires_at' => now()->subMinute()]);

    Queue::fake([SendPushNotification::class]);

    pairingConfirm($phone, $session['code'])->assertStatus(404);

    Queue::assertNothingPushed();
});

/**
 * The message wake is untouched by the type that was added beside it -- the property that made
 * appending a parameter the right shape rather than a risky one.
 */
it('leaves the message wake payload exactly as it was', function () {
    $data = (new ReflectionMethod(SendPushNotification::class, 'data'))
        ->invoke(new SendPushNotification(1, 42));

    expect($data)->toBe(['t' => 'm', 'cid' => '42'])
        ->and((new SendPushNotification(7, 42))->uniqueId())->toBe('push:7:42');
});
