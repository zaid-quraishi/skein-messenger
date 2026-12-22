<?php

declare(strict_types=1);

use App\Support\ErrorCode;

it('answers a visible correspondent, in whichever of the two states applies', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $fresh = presencePeer($ravi, 'fresh@example.com', 'fresh_one');
    $stale = presencePeer($ravi, 'stale@example.com', 'stale_one');

    // Aged past `liveness_multiplier x heartbeat_interval`, so the same peer that would answer
    // `online` answers with an instant instead. Safe because this peer issues no further
    // request -- `TouchDeviceLastSeen` would pull the value back to `now()` on the next one.
    presenceAgeDevices($stale['id'], "now() - interval '2 hours'");

    expect(presenceOf($ravi, $fresh['id']))->toBe(['state' => 'online'])
        ->and(presenceOf($ravi, $stale['id']))->toHaveKeys(['state', 'last_seen_at'])
        ->and(presenceOf($ravi, $stale['id'])['state'])->toBe('last_seen');
});

it('withholds a target who has chosen nobody, from a correspondent who could otherwise read them', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $peer = presencePeer($ravi, 'peer@example.com', 'peer_one');

    expect(presenceOf($ravi, $peer['id']))->toBe(['state' => 'online']);

    presenceSetVisibility($peer['token'], 'nobody')
        ->assertOk()
        ->assertExactJson(['visibility' => 'nobody']);

    expect(presenceOf($ravi, $peer['id']))->toBe(['state' => 'unavailable']);

    // And back, because the setting is a preference rather than a one-way door and the next
    // read is the whole restoration mechanism.
    presenceSetVisibility($peer['token'], 'everyone')->assertOk();

    expect(presenceOf($ravi, $peer['id']))->toBe(['state' => 'online']);
});

it('blinds a requester who has chosen nobody, and sends their device no instant for anyone', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    $online = presencePeer($ravi, 'online@example.com', 'online_one');
    $stale = presencePeer($ravi, 'stale@example.com', 'stale_one');

    presenceAgeDevices($stale['id'], "now() - interval '2 hours'");

    // Both readable first, and in DIFFERENT states, so what follows removes two distinct
    // answers rather than one.
    expect(presenceOf($ravi, $online['id']))->toBe(['state' => 'online'])
        ->and(presenceOf($ravi, $stale['id'])['state'])->toBe('last_seen');

    presenceSetVisibility($ravi, 'nobody')->assertOk();

    $responses = [
        presenceApi($ravi, $online['id'])->assertOk(),
        presenceApi($ravi, $stale['id'])->assertOk(),
    ];

    foreach ($responses as $response) {
        $body = (string) $response->getContent();

        // THE SERVER-SIDE PROOF. Not "the state field says unavailable" -- the whole encoded
        // body, asserted to carry no timestamp, no key that could hold one, and no trace of
        // the target's activity. A client-side implementation would ship the instant and
        // decline to draw it.
        expect($body)->toBe('{"presence":{"state":"unavailable"}}')
            ->and($body)->not->toContain('last_seen')
            ->and($body)->not->toContain('T')
            ->and($body)->not->toContain('Z');
    }

    // The hiding user's own presence is withheld from their correspondents at the same time --
    // symmetric withdrawal, not a way to observe unobserved.
    expect(presenceOf($online['token'], (int) $raviUser->id))->toBe(['state' => 'unavailable']);
});

it('suppresses presence in both directions under a block, whichever way it points', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    $blocked = presencePeer($ravi, 'blocked@example.com', 'blocked_one');

    expect(presenceOf($ravi, $blocked['id']))->toBe(['state' => 'online'])
        ->and(presenceOf($blocked['token'], (int) $raviUser->id))->toBe(['state' => 'online']);

    presenceBlock($ravi, $blocked['id']);

    // The BLOCKER loses the blocked party's presence too, which is the half a one-way rule
    // would have left out: a blocker who goes on watching somebody they have refused contact
    // with is the surveillance case a block exists to end.
    expect(presenceOf($ravi, $blocked['id']))->toBe(['state' => 'unavailable'])
        ->and(presenceOf($blocked['token'], (int) $raviUser->id))->toBe(['state' => 'unavailable']);

    // Restored by the NEXT READ with nothing re-delivered -- the property that let presence be
    // withheld by the server at all, where a profile field could only be suppressed on the
    // client.
    test()->withToken($ravi)->deleteJson("/api/v1/blocks/{$blocked['id']}")->assertNoContent();

    expect(presenceOf($ravi, $blocked['id']))->toBe(['state' => 'online'])
        ->and(presenceOf($blocked['token'], (int) $raviUser->id))->toBe(['state' => 'online']);
});

it('answers across a shared group, and a block there suppresses presence without touching the group', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    expect(presenceOf($ravi, (int) $ashaUser->id))->toBe(['state' => 'online'])
        ->and(presenceOf($asha, (int) $raviUser->id))->toBe(['state' => 'online']);

    presenceBlock($ravi, (int) $ashaUser->id);

    // Presence is a property of the two PEOPLE rather than of a conversation, so its
    // suppression is not confined to direct conversations the way the send refusal is. This is
    // NOT blocking reaching into groups: nothing inside the group changes, and both of them
    // can still send into it -- which the two sends below assert rather than assume.
    expect(presenceOf($ravi, (int) $ashaUser->id))->toBe(['state' => 'unavailable'])
        ->and(presenceOf($asha, (int) $raviUser->id))->toBe(['state' => 'unavailable']);

    send($ravi, $cid, 'still a group')->assertCreated();
    send($asha, $cid, 'still a member')->assertCreated();
});

it('stops answering once one of them has left the only conversation they shared', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    expect(presenceOf($ravi, (int) $ashaUser->id))->toBe(['state' => 'online']);

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    // `left_at IS NULL` is required of BOTH sides, so a departed member is a stranger for
    // presence purposes in either direction -- the same value a hidden target produces, by the
    // same statement.
    expect(presenceOf($ravi, (int) $ashaUser->id))->toBe(['state' => 'unavailable'])
        ->and(presenceOf($asha, (int) $raviUser->id))->toBe(['state' => 'unavailable']);
});

it('serves the setting on its own endpoint, defaulting to everyone', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    presenceGetVisibility($ravi)->assertOk()->assertExactJson(['visibility' => 'everyone']);

    presenceSetVisibility($ravi, 'nobody')->assertOk()->assertExactJson(['visibility' => 'nobody']);

    // The PUT answers the stored value, so the settings screen renders its own state from the
    // response it already has rather than following the write with a read that races it.
    presenceGetVisibility($ravi)->assertOk()->assertExactJson(['visibility' => 'nobody']);
});

it('refuses a value outside the two, permanently, before the constraint sees it', function (mixed $value) {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $response = test()->withToken($ravi)
        ->putJson('/api/v1/me/presence-visibility', ['visibility' => $value])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');

    // Permanent, never retryable: `everyone`/`nobody` is the domain and a third value cannot
    // become acceptable later, so an outbox parks the change rather than retrying it forever.
    // Reaching the `users_presence_visibility_check` constraint instead would raise a 23514 ->
    // 500, which `retryable()` classifies as RETRYABLE -- an outbox would then retry a client
    // bug for ever. The constraint is the backstop; this is the validator.
    expect(ErrorCode::from((string) $response->json('error.code'))->retryable())->toBeFalse();

    presenceGetVisibility($ravi)->assertOk()->assertExactJson(['visibility' => 'everyone']);
})->with([
    'a third tier that does not exist' => 'contacts',
    'the empty string' => '',
    'a near miss' => 'Everyone',
    'a number' => 1,
    'null' => null,
]);
