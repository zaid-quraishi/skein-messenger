<?php

declare(strict_types=1);

use App\Events\CallSignal;
use Illuminate\Support\Facades\Event;
use Illuminate\Support\Facades\Queue;

it('answers a stranger 404 on someone else\'s call, whatever the verb', function () {
    Event::fake([CallSignal::class]);
    Queue::fake();
    [$callerToken, , $calleeToken, , $cid] = callPair();
    ['token' => $stranger] = signIn('stranger@example.com', 'stranger_s');

    $callId = (int) $this->withToken($callerToken)
        ->postJson('/api/v1/calls', ['conversation_id' => $cid, 'sdp' => 'o'])->json('call_id');

    foreach (['answer' => ['sdp' => 'a'], 'decline' => [], 'end' => []] as $verb => $body) {
        $missing = $this->withToken($stranger)->postJson('/api/v1/calls/999999/'.$verb, $body)
            ->assertStatus(404)->json();

        // Byte for byte what a call id that does not exist answers.
        expect($this->withToken($stranger)->postJson("/api/v1/calls/{$callId}/{$verb}", $body)
            ->assertStatus(404)
            ->assertJsonPath('state', null)
            ->json())->toBe($missing);
    }

    // The parties themselves still collapse to the truth with 409.
    $this->withToken($callerToken)->postJson("/api/v1/calls/{$callId}/answer", ['sdp' => 'a'])
        ->assertStatus(409)->assertJsonPath('state', 'ringing');
    $this->withToken($calleeToken)->postJson("/api/v1/calls/{$callId}/answer", ['sdp' => 'a'])
        ->assertOk();
});
