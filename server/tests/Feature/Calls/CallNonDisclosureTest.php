<?php

declare(strict_types=1);

use App\Events\CallSignal;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;
use Illuminate\Support\Facades\Queue;
use Illuminate\Testing\TestResponse;

/**
 * The exact body every refusal produces. A literal rather than a value read back out of one of
 * the responses, so this file pins the WIRE SHAPE too -- `CallController::place()` hand-builds
 * this envelope rather than throwing `ApiException`, which is precisely the kind of second
 * shape a literal catches.
 */
const CALL_NOT_FOUND_BODY = '{"error":{"code":"not_found"}}';

/** `POST /calls` -- the one door every cause below arrives at. */
function callPlace(string $token, int $conversationId): TestResponse
{
    return test()->withToken($token)
        ->postJson('/api/v1/calls', ['conversation_id' => $conversationId, 'sdp' => 'v=0 offer']);
}

/**
 * @param  array<string, TestResponse>  $responses
 * @return array<string, string>
 */
function callBodies(array $responses): array
{
    return array_map(static fn (TestResponse $r): string => (string) $r->getContent(), $responses);
}

/**
 * @param  array<string, TestResponse>  $responses
 * @return array<string, int>
 */
function callStatuses(array $responses): array
{
    return array_map(static fn (TestResponse $r): int => $r->getStatusCode(), $responses);
}

it('answers all four uncallable causes with one byte-identical response', function () {
    Event::fake([CallSignal::class]);
    Queue::fake();

    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $request] = requestPair();

    // An accepted pair, which is where causes 3 and 5 have to come from: a refusal that only
    // ever fires on an unaccepted conversation would prove nothing about whether the two are
    // distinguishable.
    [$callerToken, $caller, $calleeToken, , $accepted] = callPair();
    ['token' => $stranger] = signIn('stranger@example.com', 'stranger_s');

    $responses = [
        'the request was never accepted' => callPlace($ravi, $request),
        'the same request, rung by the recipient' => callPlace($asha, $request),
        'the caller is not in the conversation' => callPlace($stranger, $accepted),
        'no such conversation' => callPlace($ravi, 9_999_999),
    ];

    // Last, because it is permanent for the rest of the test and would otherwise change what
    // cause 5 is measuring.
    test()->withToken($calleeToken)->putJson('/api/v1/blocks/'.(int) $caller->id)->assertSuccessful();
    $responses['the callee blocked the caller'] = callPlace($callerToken, $accepted);

    expect($responses)->toHaveCount(5)
        // Compared as a LABELLED map so a failure names the cause that leaked rather than
        // reporting that two strings differ.
        ->and(callStatuses($responses))->toBe(array_fill_keys(array_keys($responses), 404))
        ->and(callBodies($responses))->toBe(
            array_fill_keys(array_keys($responses), CALL_NOT_FOUND_BODY),
        );

    // Nothing rang and no row was written -- the refusal is the predicate, not a frame
    // withheld after the fact.
    Event::assertNotDispatched(CallSignal::class);
    expect(DB::table('calls')->count())->toBe(0);

    // THE CONTROL. The one pair left un-blocked and un-gated rings, so the five refusals above
    // are a gate rather than a call path that never worked.
    acceptConversation($asha, $request)->assertNoContent();
    callPlace($ravi, $request)->assertStatus(201)->assertJsonPath('state', 'ringing');
});

it('opens the call path the moment a request is accepted, and rings both users', function () {
    /*
     * THE TRANSITION, which matters more than it looks (the presence suite's point restated):
     * all five refusals above could be identical while the transition told the whole story.
     * This is the actual attack -- a stranger who tries the ring, is refused, and tries again
     * the second anything changes -- and the assertion is that NOTHING changed until the
     * recipient said yes, and everything did the moment she did.
     */
    Event::fake([CallSignal::class]);
    Queue::fake();

    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = requestPair();

    expect((string) callPlace($ravi, $cid)->assertStatus(404)->getContent())
        ->toBe(CALL_NOT_FOUND_BODY);

    Event::assertNotDispatched(CallSignal::class);

    acceptConversation($asha, $cid)->assertNoContent();

    $callId = (int) callPlace($ravi, $cid)->assertStatus(201)
        ->assertJsonPath('state', 'ringing')->json('call_id');

    expect(DB::table('calls')->find($callId)->state)->toBe('ringing');

    Event::assertDispatched(CallSignal::class, fn (CallSignal $e) => $e->t === 'call.offer'
        && $e->d['call_id'] === $callId
        && collect($e->userIds)->sort()->values()->all()
            === collect([$raviId, $ashaId])->sort()->values()->all());
});
