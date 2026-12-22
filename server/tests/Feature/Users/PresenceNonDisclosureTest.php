<?php

declare(strict_types=1);

use Illuminate\Testing\TestResponse;

/**
 * The exact body every refusal produces. A literal rather than a value read back from one of
 * the responses, so this file pins the WIRE SHAPE too: a change to the encoding fails here
 * even if all seven stayed identical to each other.
 */
const PRESENCE_UNAVAILABLE_BODY = '{"presence":{"state":"unavailable"}}';

/**
 * @param  array<string, TestResponse>  $responses
 * @return array<string, string>
 */
function presenceBodies(array $responses): array
{
    return array_map(static fn (TestResponse $r): string => (string) $r->getContent(), $responses);
}

/**
 * @param  array<string, TestResponse>  $responses
 * @return array<string, int>
 */
function presenceStatuses(array $responses): array
{
    return array_map(static fn (TestResponse $r): int => $r->getStatusCode(), $responses);
}

it('answers all seven refusal causes with one byte-identical response', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    // Four peers, each sharing an ACCEPTED direct conversation with the requester, so the
    // shared-conversation gate is satisfied for all of them and the ONLY thing separating the
    // refusals below from the control is the cause under test.
    $hidden = presencePeer($ravi, 'hidden@example.com', 'hidden_one');
    $iBlocked = presencePeer($ravi, 'iblocked@example.com', 'i_blocked');
    $blockedMe = presencePeer($ravi, 'blockedme@example.com', 'blocked_me');
    $control = presencePeer($ravi, 'control@example.com', 'control_one');

    // Signed in, real, visible -- and sharing nothing with the requester.
    ['user' => $stranger] = signIn('stranger@example.com', 'stranger');

    // Signed in, real, visible, and sharing exactly one conversation with the requester: the
    // message request the requester opened and they never answered. `presencePeer()` without
    // its accept, which is the whole difference between this peer and the control.
    ['user' => $requested] = signIn('requested@example.com', 'requested_one');
    test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $requested->id])
        ->assertOk();

    presenceSetVisibility($hidden['token'], 'nobody')->assertOk();
    presenceBlock($ravi, $iBlocked['id']);
    presenceBlock($blockedMe['token'], (int) $raviUser->id);

    $responses = [
        'the target hid their presence' => presenceApi($ravi, $hidden['id']),
        'the requester blocked the target' => presenceApi($ravi, $iBlocked['id']),
        'the target blocked the requester' => presenceApi($ravi, $blockedMe['id']),
        'they share no conversation' => presenceApi($ravi, (int) $stranger->id),
        'no such user' => presenceApi($ravi, 9_999_999),
        'the target has not accepted the request' => presenceApi($ravi, (int) $requested->id),
    ];

    expect(presenceOf($ravi, $control['id']))->toBe(['state' => 'online']);

    // Cause 2 LAST, because hiding blinds the requester for every target including the control
    // -- which is the reciprocity, and the reason the ordering is a property of the test
    // rather than an accident of it.
    presenceSetVisibility($ravi, 'nobody')->assertOk();
    $responses['the requester hid their own presence'] = presenceApi($ravi, $control['id']);

    expect($responses)->toHaveCount(7)
        // Compared as a LABELLED map so a failure names the cause that leaked rather than
        // reporting that two strings differ.
        ->and(presenceStatuses($responses))->toBe(array_fill_keys(array_keys($responses), 200))
        ->and(presenceBodies($responses))->toBe(
            array_fill_keys(array_keys($responses), PRESENCE_UNAVAILABLE_BODY),
        );
});

it('answers a newly blocked reader exactly as it answers a hidden target', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    $blocker = presencePeer($ravi, 'blocker@example.com', 'blocker_one');
    $hidden = presencePeer($ravi, 'hidden@example.com', 'hidden_one');

    presenceSetVisibility($hidden['token'], 'nobody')->assertOk();

    // BEFORE: a real answer, so what follows is a transition and not a route that never
    // worked.
    expect(presenceOf($ravi, $blocker['id']))->toBe(['state' => 'online']);

    presenceBlock($blocker['token'], (int) $raviUser->id);

    // AFTER: byte-identical to a target who simply hides. The requester can see that SOMETHING
    // changed -- that is the accepted residual, and the honest limit of any presence system
    // with an off switch -- but nothing in the response, its status or its shape says which of
    // the two happened.
    $afterBlock = presenceApi($ravi, $blocker['id']);
    $hiddenTarget = presenceApi($ravi, $hidden['id']);

    expect($afterBlock->getStatusCode())->toBe($hiddenTarget->getStatusCode())
        ->and($afterBlock->getContent())->toBe($hiddenTarget->getContent())
        ->and($afterBlock->getContent())->toBe(PRESENCE_UNAVAILABLE_BODY);
});

it('answers an unaccepted request exactly as it answers a hidden target, until it is accepted', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $hidden = presencePeer($ravi, 'hidden@example.com', 'hidden_one');
    presenceSetVisibility($hidden['token'], 'nobody')->assertOk();

    // A stranger the requester has just written to: real, visible, and sharing exactly one
    // conversation -- the request itself.
    ['token' => $peer, 'user' => $peerUser] = signIn('requested@example.com', 'requested_one');

    $cid = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $peerUser->id])
        ->assertOk()
        ->json('conversation.id');

    // BEFORE: byte-identical to a target who simply hides, so opening a DM buys a stranger no
    // signal at all -- not even the shape of one.
    $requested = presenceApi($ravi, (int) $peerUser->id);
    $hiddenTarget = presenceApi($ravi, $hidden['id']);

    expect($requested->getStatusCode())->toBe($hiddenTarget->getStatusCode())
        ->and($requested->getContent())->toBe($hiddenTarget->getContent())
        ->and($requested->getContent())->toBe(PRESENCE_UNAVAILABLE_BODY);

    acceptConversation($peer, $cid)->assertNoContent();

    // AFTER: a real answer, evaluated at read time with nothing to invalidate.
    expect(presenceOf($ravi, (int) $peerUser->id))->toBe(['state' => 'online']);
});

it('never reveals a cause through a status code, on any of the seven', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    $peer = presencePeer($ravi, 'peer@example.com', 'peer_one');

    // A 404 for an unknown id would be a user-enumeration oracle answered one request at a
    // time; a 403 for a hidden or blocking target would be a block notification. Both are 200
    // here, and so is a malformed id -- `(int)` on a non-numeric segment is 0, which names no
    // user, so it is the same answer by the same statement rather than a second refusal shape.
    presenceBlock($peer['token'], (int) $raviUser->id);

    foreach ([$peer['id'], 9_999_999, 0] as $id) {
        presenceApi($ravi, $id)
            ->assertOk()
            ->assertExactJson(['presence' => ['state' => 'unavailable']]);
    }

    presenceApi($ravi, 'not-a-number')
        ->assertOk()
        ->assertExactJson(['presence' => ['state' => 'unavailable']]);
});
