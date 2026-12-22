<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Testing\TestResponse;

function roster(string $token, int|string $cid): TestResponse
{
    return test()->withToken($token)->getJson("/api/v1/conversations/{$cid}/participants");
}

it('returns the full roster with roles and the profiles to render it', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['user' => $boUser] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}/role", ['role' => 'admin'])
        ->assertNoContent();

    $payload = roster($ravi, $cid)->assertOk()->json();

    $roles = array_column($payload['participants'], 'role', 'user_id');

    expect($payload['participants'])->toHaveCount(3)
        ->and($roles[(int) $raviUser->id])->toBe('admin')
        ->and($roles[(int) $ashaUser->id])->toBe('admin')
        ->and($roles[(int) $boUser->id])->toBe('member')
        ->and(array_keys($payload['participants'][0]))->toBe(['user_id', 'role', 'joined_at'])
        // Names, not bare ids: the client renders the member list from one request, which is
        // the whole reason this endpoint exists.
        ->and(array_column($payload['users'], 'id'))
        ->toBe([(int) $raviUser->id, (int) $ashaUser->id, (int) $boUser->id])
        ->and(array_keys($payload['users'][0]))->toBe(['id', 'username', 'display_name', 'avatar_url', 'about']);
});

it('omits a departed member while keeping their record and their messages', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    send($asha, $cid, 'off to the airport')->assertStatus(201);

    test()->withToken($ravi)->deleteJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}")
        ->assertNoContent();

    $payload = roster($ravi, $cid)->assertOk()->json();

    expect(array_column($payload['participants'], 'user_id'))->not->toContain((int) $ashaUser->id)
        ->and(array_column($payload['users'], 'id'))->not->toContain((int) $ashaUser->id)
        // The record is retained with `left_at` set, so their message keeps its attribution.
        // Resolving that profile is what `GET /users?ids=` is for.
        ->and(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->count())
        ->toBe(1);
});

it('carries no watermark field anywhere in the payload', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    send($ravi, $cid, 'anyone free saturday')->assertStatus(201);

    $body = roster($ravi, $cid)->assertOk()->getContent();

    /*
     * Watermarks belong to the delta and to the tick aggregate. Repeating them here would
     * create a second source for a fact that changes every second, and the two would be
     * observably inconsistent the moment anyone read a message between the two requests.
     */
    foreach (['last_read_seq', 'last_read_at', 'last_delivered_seq', 'last_delivered_at', 'unread'] as $field) {
        expect($body)->not->toContain($field);
    }
});

it('refuses a non-participant and a nonexistent id identically, leaking neither content nor membership', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['token' => $outsider] = signIn('mallory@example.com', 'mallory_v');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    send($ravi, $cid, 'the address is 14 Rowan Street')->assertStatus(201);

    $notMine = roster($outsider, $cid)->assertNotFound();
    $noSuchThing = roster($outsider, 999999)->assertNotFound();

    // One gate, one query, one failure: "not yours" and "no such thing" are byte-identical, so
    // the endpoint cannot become a membership oracle.
    expect($notMine->getContent())->toBe($noSuchThing->getContent())
        ->and($notMine->getContent())->not->toContain('Rowan Street')
        ->and($notMine->getContent())->not->toContain('asha')
        ->and($notMine->getContent())->not->toContain((string) $ashaUser->id);
});

it('refuses a member who has left, exactly as it refuses a stranger', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');
    ['token' => $outsider] = signIn('mallory@example.com', 'mallory_v');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    expect(roster($asha, $cid)->assertNotFound()->getContent())
        ->toBe(roster($outsider, $cid)->assertNotFound()->getContent());
});

it('answers for a DM as well, because the path names a conversation and not a group', function () {
    ['ravi' => $ravi, 'cid' => $cid, 'ravi_id' => $raviId, 'asha_id' => $ashaId] = pair();

    $payload = roster($ravi, $cid)->assertOk()->json();

    expect(array_column($payload['participants'], 'user_id'))
        ->toBe([min($raviId, $ashaId), max($raviId, $ashaId)]);
});
