<?php

declare(strict_types=1);

use App\Models\User;
use Illuminate\Support\Facades\DB;
use Illuminate\Testing\TestResponse;

function lookup(string $token, array $query): TestResponse
{
    return test()->withToken($token)->getJson('/api/v1/users?'.http_build_query($query));
}

it('resolves an exact username case-insensitively', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');

    // The whole profile object, not just the id: this is the shape a client parses, and it is
    // the one `ConversationSerialiser::users()` emits everywhere else. (`signIn()` gives every
    // user the same display name.)
    foreach (['asha', 'ASHA', 'AsHa'] as $spelling) {
        expect(lookup($ravi, ['username' => $spelling])->assertOk()->json('user'))
            ->toBe([
                'id' => (int) $ashaUser->id,
                'username' => 'asha',
                'display_name' => 'Ravi Kulkarni',
                'avatar_url' => null,
                'about' => null,
            ]);
    }
});

it('returns byte-identical 404s for an unknown username and a provisional account', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    // A provisional credential exists as a user row with a null username, so it is unreachable
    // by name -- and the refusal must not say so.
    signIn('new@example.com', username: null);

    expect(User::query()->whereNull('username')->count())->toBe(1);

    $unknown = lookup($ravi, ['username' => 'nobody_here'])->assertNotFound();
    $provisional = lookup($ravi, ['username' => 'new_person'])->assertNotFound();

    expect($provisional->getContent())->toBe($unknown->getContent())
        ->and($unknown->json('error.code'))->toBe('not_found');
});

it('never resolves a prefix, a suffix or a substring', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    signIn('asha@example.com', 'asha_bhatt');

    foreach (['asha', 'asha_', 'sha_bhatt', 'asha_bhatt_x', 'a'] as $probe) {
        lookup($ravi, ['username' => $probe])->assertNotFound();
    }

    lookup($ravi, ['username' => 'asha_bhatt'])->assertOk();
});

it('throttles the username path so the namespace cannot be walked', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    signIn('asha@example.com', 'asha');

    /*
     * Sixty SUCCESSFUL lookups, not 404s: `ThrottleClientErrors` terminates a device at sixty
     * 4xx in a window, so probing with misses would prove which limiter fired rather than this
     * one.
     */
    for ($i = 0; $i < 60; $i++) {
        lookup($ravi, ['username' => 'asha'])->assertOk();
    }

    $throttled = lookup($ravi, ['username' => 'asha'])->assertStatus(429);

    $throttled->assertJsonPath('error.code', 'rate_limited')->assertHeader('Retry-After');

    expect($throttled->json('error.retry_after'))->toBeGreaterThan(0);
});

it('rejects a request naming neither parameter, and one naming both', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');

    lookup($ravi, [])->assertStatus(422);
    lookup($ravi, ['username' => 'asha', 'ids' => (string) $ashaUser->id])->assertStatus(422);
    lookup($ravi, ['ids' => 'asha'])->assertStatus(422);
});

it('resolves ids of users sharing a conversation and omits the rest without erroring', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['token' => $bo, 'user' => $boUser] = signIn('bo@example.com', 'bo_carter');
    ['user' => $strangerUser] = signIn('mallory@example.com', 'mallory_v');

    // Ravi shares a group with Asha and a DM with nobody else; Bo shares only with the
    // stranger, so neither is visible to Ravi.
    createGroup($ravi, ['asha'])->assertStatus(201);

    test()->withToken($bo)->postJson('/api/v1/conversations', ['peer_user_id' => $strangerUser->id])->assertOk();

    $ids = implode(',', [$ashaUser->id, $boUser->id, $strangerUser->id, 999999]);

    expect(array_column(lookup($ravi, ['ids' => $ids])->assertOk()->json('users'), 'id'))
        ->toBe([(int) $ashaUser->id]);
});

it('resolves a departed member of a shared group, which is what the endpoint exists for', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    $seq = (int) send($asha, $cid, 'handing over the keys')->assertStatus(201)->json('d.seq');

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    // Their message is still there, still attributed, and the roster endpoint cannot cover
    // them by definition -- so this is the only way to name them.
    expect((int) DB::table('messages')->where('conversation_id', $cid)->where('seq', $seq)->value('sender_id'))
        ->toBe((int) $ashaUser->id)
        ->and(array_column(lookup($ravi, ['ids' => (string) $ashaUser->id])->assertOk()->json('users'), 'id'))
        ->toBe([(int) $ashaUser->id]);
});

it('requires the requester own participation to be current', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');
    ['user' => $boUser] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    expect(array_column(lookup($asha, ['ids' => (string) $boUser->id])->assertOk()->json('users'), 'id'))
        ->toBe([(int) $boUser->id]);

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    expect(lookup($asha, ['ids' => (string) $boUser->id])->assertOk()->json('users'))->toBe([]);
});

it('caps a batch at a hundred ids', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    lookup($ravi, ['ids' => implode(',', range(1, 100))])->assertOk();

    lookup($ravi, ['ids' => implode(',', range(1, 101))])
        ->assertStatus(422)
        ->assertJsonPath('error.fields.ids', ['too_many']);
});
