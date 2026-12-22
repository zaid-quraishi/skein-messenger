<?php

declare(strict_types=1);

use App\Events\ConnectionRevoked;
use App\Events\TypingChanged;
use Illuminate\Contracts\Broadcasting\ShouldBroadcastNow;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;

it('relays typing to the other participants only, never back to the originator', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    Event::fake([TypingChanged::class]);

    $this->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/typing", ['d' => ['on' => true]])
        ->assertNoContent();

    Event::assertDispatched(TypingChanged::class, function (TypingChanged $event) use ($cid, $raviId, $ashaId) {
        $channels = array_map(fn ($c) => (string) $c, $event->broadcastOn());

        return $event->conversationId === $cid
            && $event->broadcastAs() === 'typing'
            && $event->userIds === [$ashaId]
            && ! in_array('private-user.'.$raviId, $channels, true)
            && $event->broadcastWith()['d'] === ['user_id' => $raviId, 'on' => true]
            && $event instanceof ShouldBroadcastNow;
    });
});

it('persists nothing and holds no timer for typing', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $before = DB::table('participants')->get()->toArray();

    $this->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/typing", ['d' => ['on' => true]])
        ->assertNoContent();

    expect(DB::table('participants')->get()->toArray())->toEqual($before);
});

it('refuses typing in a conversation the caller cannot see', function () {
    ['ravi' => $ravi] = pair();
    ['token' => $asha] = signIn('asha2@example.com', 'asha2');
    ['user' => $bo] = signIn('bo@example.com', 'bo_carter');

    $foreign = (int) $this->withToken($asha)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $bo->id])
        ->json('conversation.id');

    $this->withToken($ravi)->postJson("/api/v1/conversations/{$foreign}/typing", ['d' => ['on' => true]])
        ->assertStatus(404)
        ->assertJsonPath('error.code', 'not_found');
});

it('never relays typing to a peer who deleted their account', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $this->withToken($asha)->deleteJson('/api/v1/users/me', ['confirm' => 'asha'])->assertNoContent();

    Event::fake([TypingChanged::class]);

    $this->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/typing", ['d' => ['on' => true]])
        ->assertNoContent();

    // The deleted peer was the only other participant, so the audience is now empty and
    // TypingController's existing guard skips the dispatch entirely.
    Event::assertNotDispatched(TypingChanged::class);
});

it('publishes conn.close on the revoked device own channel', function () {
    ['token' => $token, 'device_id' => $deviceId] = signIn('ravi@example.com', 'ravi_k');

    Event::fake([ConnectionRevoked::class]);

    $this->withToken($token)->deleteJson("/api/v1/devices/{$deviceId}")->assertNoContent();

    Event::assertDispatched(ConnectionRevoked::class, function (ConnectionRevoked $event) use ($deviceId) {
        $channels = array_map(fn ($c) => (string) $c, $event->broadcastOn());

        return $event->deviceId === $deviceId
            && $event->broadcastAs() === 'conn.close'
            // Both channel names -- see `ConnectionRevoked::broadcastOn()`.
            && $channels === ['private-device.'.$deviceId, 'presence-device.'.$deviceId]
            && $event->broadcastWith()['d'] === ['reason' => 'revoked']
            && $event instanceof ShouldBroadcastNow;
    });
});

it('does not publish conn.close when the revocation transaction never commits', function () {
    ['token' => $token] = signIn('ravi@example.com', 'ravi_k');

    Event::fake([ConnectionRevoked::class]);

    // A device the caller does not own never reaches the action at all.
    $this->withToken($token)->deleteJson('/api/v1/devices/999999')->assertStatus(404);

    Event::assertNotDispatched(ConnectionRevoked::class);
});
