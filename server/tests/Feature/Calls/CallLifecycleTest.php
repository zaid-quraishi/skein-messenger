<?php

declare(strict_types=1);

use App\Actions\Calls\TransitionCall;
use App\Events\CallSignal;
use App\Jobs\TimeoutCall;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;
use Illuminate\Support\Facades\Queue;

it('places a call: ringing row, offer fanned to both users, timeout queued', function () {
    Event::fake([CallSignal::class]);
    Queue::fake([TimeoutCall::class]);
    [$callerToken, $caller, , $callee, $cid] = callPair();

    $response = $this->withToken($callerToken)->postJson('/api/v1/calls', [
        'conversation_id' => $cid, 'sdp' => 'v=0 offer',
    ])->assertStatus(201)->assertJsonPath('state', 'ringing');

    $callId = (int) $response->json('call_id');
    expect(DB::table('calls')->find($callId)->state)->toBe('ringing');

    Event::assertDispatched(CallSignal::class, function (CallSignal $e) use ($caller, $callee, $callId) {
        return $e->t === 'call.offer'
            && $e->d['call_id'] === $callId
            && $e->d['sdp'] === 'v=0 offer'
            && collect($e->userIds)->sort()->values()->all()
                === collect([(int) $caller->id, (int) $callee->id])->sort()->values()->all();
    });
    Queue::assertPushed(TimeoutCall::class, fn (TimeoutCall $j) => $j->callId === $callId);
});

it('first answer wins and the loser collapses to the truth with 409', function () {
    Event::fake([CallSignal::class]);
    Queue::fake();
    [$callerToken, , $calleeToken, , $cid] = callPair();

    $callId = (int) $this->withToken($callerToken)
        ->postJson('/api/v1/calls', ['conversation_id' => $cid, 'sdp' => 'o'])->json('call_id');

    $this->withToken($calleeToken)->postJson("/api/v1/calls/{$callId}/answer", ['sdp' => 'a'])
        ->assertStatus(200)->assertJsonPath('state', 'active');

    // The raced second answer (same user's other device answers late).
    $this->withToken($calleeToken)->postJson("/api/v1/calls/{$callId}/answer", ['sdp' => 'a2'])
        ->assertStatus(409)->assertJsonPath('state', 'active');

    Event::assertDispatched(CallSignal::class, fn (CallSignal $e) => $e->t === 'call.answer' && $e->d['sdp'] === 'a');
});

it('the caller cannot answer their own call', function () {
    Event::fake([CallSignal::class]);
    Queue::fake();
    [$callerToken, , , , $cid] = callPair();

    $callId = (int) $this->withToken($callerToken)
        ->postJson('/api/v1/calls', ['conversation_id' => $cid, 'sdp' => 'o'])->json('call_id');

    $this->withToken($callerToken)->postJson("/api/v1/calls/{$callId}/answer", ['sdp' => 'x'])
        ->assertStatus(409)->assertJsonPath('state', 'ringing');
});

it('decline, cancel and completed are ends with names', function () {
    Event::fake([CallSignal::class]);
    Queue::fake();
    [$callerToken, , $calleeToken, , $cid] = callPair();

    // Decline.
    $id1 = (int) $this->withToken($callerToken)
        ->postJson('/api/v1/calls', ['conversation_id' => $cid, 'sdp' => 'o'])->json('call_id');
    $this->withToken($calleeToken)->postJson("/api/v1/calls/{$id1}/decline")
        ->assertStatus(200)->assertJsonPath('reason', 'declined');

    // Cancel during ring.
    $id2 = (int) $this->withToken($callerToken)
        ->postJson('/api/v1/calls', ['conversation_id' => $cid, 'sdp' => 'o'])->json('call_id');
    $this->withToken($callerToken)->postJson("/api/v1/calls/{$id2}/end")
        ->assertStatus(200)->assertJsonPath('reason', 'cancelled');

    // Completed after answer.
    $id3 = (int) $this->withToken($callerToken)
        ->postJson('/api/v1/calls', ['conversation_id' => $cid, 'sdp' => 'o'])->json('call_id');
    $this->withToken($calleeToken)->postJson("/api/v1/calls/{$id3}/answer", ['sdp' => 'a']);
    $this->withToken($calleeToken)->postJson("/api/v1/calls/{$id3}/end")
        ->assertStatus(200)->assertJsonPath('reason', 'completed');

    expect(DB::table('calls')->whereIn('id', [$id1, $id2, $id3])->pluck('reason')->sort()->values()->all())
        ->toBe(['cancelled', 'completed', 'declined']);
});

it('excludes a party who deleted their account mid-call from a call-transition frame', function () {
    Event::fake([CallSignal::class]);
    Queue::fake();
    [$callerToken, $caller, $calleeToken, $callee, $cid] = callPair();

    $callId = (int) $this->withToken($callerToken)
        ->postJson('/api/v1/calls', ['conversation_id' => $cid, 'sdp' => 'o'])->json('call_id');

    $this->withToken($callerToken)->deleteJson('/api/v1/users/me', ['confirm' => $caller->username])
        ->assertNoContent();

    Event::fake([CallSignal::class]); // reset capture: only the decline below matters

    $this->withToken($calleeToken)->postJson("/api/v1/calls/{$callId}/decline")
        ->assertStatus(200)->assertJsonPath('reason', 'declined');

    Event::assertDispatched(CallSignal::class, fn (CallSignal $e) => $e->t === 'call.end'
        && $e->userIds === [(int) $callee->id]);
});

it('a busy callee rings nobody and the caller learns busy', function () {
    Event::fake([CallSignal::class]);
    Queue::fake();
    [$callerToken, , $calleeToken, $callee, $cid] = callPair();
    ['token' => $thirdToken] = signIn('third@example.com', 'third_t');

    $callId = (int) $this->withToken($callerToken)
        ->postJson('/api/v1/calls', ['conversation_id' => $cid, 'sdp' => 'o'])->json('call_id');
    $this->withToken($calleeToken)->postJson("/api/v1/calls/{$callId}/answer", ['sdp' => 'a']);

    $cid2 = (int) $this->withToken($thirdToken)->postJson('/api/v1/conversations', [
        'type' => 'dm', 'peer_user_id' => $callee->id,
    ])->json('conversation.id');
    acceptConversation($calleeToken, $cid2)->assertNoContent();

    Event::fake([CallSignal::class]); // reset capture: only the busy place below matters
    $this->withToken($thirdToken)->postJson('/api/v1/calls', ['conversation_id' => $cid2, 'sdp' => 'o2'])
        ->assertStatus(200)->assertJsonPath('state', 'ended')->assertJsonPath('reason', 'busy');

    Event::assertNotDispatched(CallSignal::class);
});

it('the ring timeout marks a still-ringing call missed and is a no-op after answer', function () {
    Event::fake([CallSignal::class]);
    Queue::fake();
    [$callerToken, , $calleeToken, , $cid] = callPair();

    $id = (int) $this->withToken($callerToken)
        ->postJson('/api/v1/calls', ['conversation_id' => $cid, 'sdp' => 'o'])->json('call_id');

    (new TimeoutCall($id))->handle(app(TransitionCall::class));
    expect(DB::table('calls')->find($id)->reason)->toBe('missed');

    // And the answered case: the guard misses, nothing changes.
    $id2 = (int) $this->withToken($callerToken)
        ->postJson('/api/v1/calls', ['conversation_id' => $cid, 'sdp' => 'o'])->json('call_id');
    $this->withToken($calleeToken)->postJson("/api/v1/calls/{$id2}/answer", ['sdp' => 'a']);
    (new TimeoutCall($id2))->handle(app(TransitionCall::class));
    expect(DB::table('calls')->find($id2)->state)->toBe('active');
});

it('relays ice blind while live and refuses it terminal', function () {
    Event::fake([CallSignal::class]);
    Queue::fake();
    [$callerToken, , $calleeToken, , $cid] = callPair();

    $id = (int) $this->withToken($callerToken)
        ->postJson('/api/v1/calls', ['conversation_id' => $cid, 'sdp' => 'o'])->json('call_id');

    $this->withToken($calleeToken)->postJson("/api/v1/calls/{$id}/ice", ['candidate' => 'candidate:1'])
        ->assertStatus(200);
    Event::assertDispatched(CallSignal::class, fn (CallSignal $e) => $e->t === 'call.ice' && $e->d['candidate'] === 'candidate:1');

    $this->withToken($callerToken)->postJson("/api/v1/calls/{$id}/end"); // cancel
    $this->withToken($calleeToken)->postJson("/api/v1/calls/{$id}/ice", ['candidate' => 'candidate:2'])
        ->assertStatus(409);
});

it('a non-participant of the dm cannot place, and a stranger cannot ice', function () {
    Event::fake([CallSignal::class]);
    Queue::fake();
    [$callerToken, , , , $cid] = callPair();
    ['token' => $strangerToken] = signIn('stranger@example.com', 'stranger_s');

    $this->withToken($strangerToken)->postJson('/api/v1/calls', ['conversation_id' => $cid, 'sdp' => 'o'])
        ->assertStatus(404);

    $id = (int) $this->withToken($callerToken)
        ->postJson('/api/v1/calls', ['conversation_id' => $cid, 'sdp' => 'o'])->json('call_id');
    $this->withToken($strangerToken)->postJson("/api/v1/calls/{$id}/ice", ['candidate' => 'c'])
        ->assertStatus(404);
});

it('mints verifiable hour-scoped turn credentials and 503s unconfigured', function () {
    [$callerToken] = callPair();

    config(['skein.turn_secret' => 'test-secret', 'skein.turn_host' => 'turn.example.com']);
    $json = $this->withToken($callerToken)->getJson('/api/v1/calls/turn-credentials')
        ->assertStatus(200)->json();

    [$expiry] = explode(':', $json['username']);
    expect((int) $expiry)->toBeGreaterThan(time() + 3500)->toBeLessThan(time() + 3700)
        ->and($json['credential'])
        ->toBe(base64_encode(hash_hmac('sha1', $json['username'], 'test-secret', true)))
        ->and($json['uris'])->toContain('stun:turn.example.com:3478');

    config(['skein.turn_secret' => '', 'skein.turn_host' => '']);
    $this->withToken($callerToken)->getJson('/api/v1/calls/turn-credentials')->assertStatus(503);
});

it('blocking makes a dm uncallable, indistinguishably', function () {
    Event::fake([CallSignal::class]);
    Queue::fake();
    [$callerToken, $caller, $calleeToken, , $cid] = callPair();

    $this->withToken($calleeToken)->putJson('/api/v1/blocks/'.(int) $caller->id)
        ->assertSuccessful();

    $this->withToken($callerToken)->postJson('/api/v1/calls', ['conversation_id' => $cid, 'sdp' => 'o'])
        ->assertStatus(404);
    Event::assertNotDispatched(CallSignal::class);
});

it('places a video call: kind on the row and on the offer frame', function () {
    Event::fake([CallSignal::class]);
    Queue::fake([TimeoutCall::class]);
    [$callerToken, , , , $cid] = callPair();

    $response = $this->withToken($callerToken)->postJson('/api/v1/calls', [
        'conversation_id' => $cid, 'sdp' => 'v=0 video offer', 'kind' => 'video',
    ])->assertStatus(201)->assertJsonPath('state', 'ringing');

    $callId = (int) $response->json('call_id');
    expect(DB::table('calls')->find($callId)->kind)->toBe('video');

    Event::assertDispatched(CallSignal::class, fn (CallSignal $e) => $e->t === 'call.offer'
        && $e->d['call_id'] === $callId
        && $e->d['kind'] === 'video');
});

it('defaults to voice when kind is omitted, and rejects an invented kind', function () {
    Event::fake([CallSignal::class]);
    Queue::fake();
    [$callerToken, , , , $cid] = callPair();

    $callId = (int) $this->withToken($callerToken)
        ->postJson('/api/v1/calls', ['conversation_id' => $cid, 'sdp' => 'o'])->json('call_id');
    expect(DB::table('calls')->find($callId)->kind)->toBe('voice');
    Event::assertDispatched(CallSignal::class, fn (CallSignal $e) => $e->d['kind'] === 'voice');

    $this->withToken($callerToken)->postJson('/api/v1/calls', [
        'conversation_id' => $cid, 'sdp' => 'o2', 'kind' => 'hologram',
    ])->assertStatus(422);
    expect(DB::table('calls')->where('kind', 'hologram')->exists())->toBeFalse();
});

it('video calls share the voice lifecycle: busy short-circuits and decline names itself', function () {
    Event::fake([CallSignal::class]);
    Queue::fake();
    [$callerToken, , $calleeToken, , $cid] = callPair();

    $callId = (int) $this->withToken($callerToken)
        ->postJson('/api/v1/calls', ['conversation_id' => $cid, 'sdp' => 'o', 'kind' => 'video'])
        ->json('call_id');

    // A second video place while the first rings: busy row, nobody rang.
    ['token' => $thirdToken] = signIn('third@example.com', 'third_c');
    $cid2 = (int) $this->withToken($calleeToken)->postJson('/api/v1/conversations', [
        'type' => 'dm', 'peer_user_id' => (int) DB::table('users')->where('username', 'third_c')->value('id'),
    ])->json('conversation.id');
    acceptConversation($thirdToken, $cid2)->assertNoContent();
    $this->withToken($calleeToken)->postJson('/api/v1/calls', [
        'conversation_id' => $cid2, 'sdp' => 'o', 'kind' => 'video',
    ])->assertStatus(200)->assertJsonPath('reason', 'busy');

    // And the ringing video call declines exactly as voice does.
    $this->withToken($calleeToken)->postJson("/api/v1/calls/{$callId}/decline")
        ->assertStatus(200)->assertJsonPath('reason', 'declined');
    expect(DB::table('calls')->find($callId))
        ->kind->toBe('video')
        ->state->toBe('ended')
        ->reason->toBe('declined');
});
