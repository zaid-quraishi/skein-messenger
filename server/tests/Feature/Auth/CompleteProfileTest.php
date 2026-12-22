<?php

declare(strict_types=1);

use App\Models\User;
use Illuminate\Support\Facades\DB;

function provisional(string $email = 'new@example.com', string $name = 'Pixel 8'): array
{
    return signIn($email, username: null, deviceName: $name);
}

it('completes a provisional profile and creates saved messages', function () {
    ['token' => $token, 'user' => $user] = provisional();

    $this->withToken($token)->postJson('/api/v1/auth/profile', [
        'username' => 'Ravi_K',
        'display_name' => '  Ravi Kulkarni  ',
    ])
        ->assertOk()
        ->assertJsonPath('user.username', 'Ravi_K')
        ->assertJsonPath('user.display_name', 'Ravi Kulkarni');

    $user->refresh();
    expect($user->username)->toBe('Ravi_K');

    // Saved Messages: one conversation with lo = hi = self and ONE participant.
    $conversation = DB::table('conversations')->where('dm_lo_user_id', $user->id)->first();

    expect($conversation)->not->toBeNull()
        ->and($conversation->dm_hi_user_id)->toBe($user->id)
        ->and($conversation->type)->toBe('dm')
        ->and(DB::table('participants')->where('conversation_id', $conversation->id)->count())->toBe(1);

    expect(DB::table('auth_events')->where('outcome', 'profile_completed')->count())->toBe(1);
});

it('lifts the profile-only restriction on the same credential', function () {
    ['token' => $token] = provisional();

    $this->withToken($token)->getJson('/api/v1/devices')
        ->assertStatus(403)
        ->assertJsonPath('error.code', 'profile_required');

    $this->withToken($token)->postJson('/api/v1/auth/profile', [
        'username' => 'ravi_k', 'display_name' => 'Ravi',
    ])->assertOk();

    $this->withToken($token)->getJson('/api/v1/devices')->assertOk();
});

it('refuses an already complete profile with 409', function () {
    ['token' => $token] = signIn('ravi@example.com', 'ravi_k');

    $this->withToken($token)->postJson('/api/v1/auth/profile', [
        'username' => 'other_name', 'display_name' => 'Other',
    ])
        ->assertStatus(409)
        ->assertJsonPath('error.code', 'profile_already_complete');

    expect(User::query()->firstOrFail()->username)->toBe('ravi_k');
});

it('refuses a case-insensitive username collision with 409', function () {
    signIn('a@example.com', 'Ravi_K');
    ['token' => $token] = provisional('b@example.com');

    $this->withToken($token)->postJson('/api/v1/auth/profile', [
        'username' => 'RAVI_K', 'display_name' => 'Impostor',
    ])
        ->assertStatus(409)
        ->assertJsonPath('error.code', 'username_taken');

    expect(User::query()->where('email', 'b@example.com')->firstOrFail()->username)->toBeNull();
});

it('refuses a reserved username with 422 username_reserved', function (string $username) {
    ['token' => $token] = provisional();

    $this->withToken($token)->postJson('/api/v1/auth/profile', [
        'username' => $username, 'display_name' => 'Someone',
    ])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'username_reserved');
})->with(['admin', 'Support', 'SKEIN', 'NoReply', 'everyone']);

it('rejects malformed usernames with 422 validation_failed', function (string $username) {
    ['token' => $token] = provisional();

    $this->withToken($token)->postJson('/api/v1/auth/profile', [
        'username' => $username, 'display_name' => 'Someone',
    ])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonStructure(['error' => ['fields' => ['username']]]);
})->with([
    'ab', str_repeat('a', 31), '1abc', '_abc', 'abc_', 'a__b', 'a b', 'a-b', 'a.b', 'a@b', 'ábc', 'ab😀',
]);

it('accepts usernames at both length boundaries', function (string $username) {
    ['token' => $token] = provisional();

    $this->withToken($token)->postJson('/api/v1/auth/profile', [
        'username' => $username, 'display_name' => 'Someone',
    ])->assertOk();
})->with(['abc', 'a'.str_repeat('b', 28).'c']);

it('rejects invalid display names with 422 and leaves the account untouched', function (string $displayName) {
    ['token' => $token, 'user' => $user] = provisional();

    $this->withToken($token)->postJson('/api/v1/auth/profile', [
        'username' => 'ravi_k', 'display_name' => $displayName,
    ])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonStructure(['error' => ['fields' => ['display_name']]]);

    $user->refresh();
    expect($user->username)->toBeNull()->and($user->display_name)->toBeNull();
})->with([
    'empty' => [''],
    'whitespace only' => ['   '],
    'too long' => [str_repeat('a', 51)],
    'line break' => ["Ravi\nKulkarni"],
    'control character' => ["Ravi\x07"],
    'zero width' => ["Ravi\u{200B}Kulkarni"],
    'bidi override' => ["Ravi\u{202E}Kulkarni"],
]);

it('accepts non-Latin scripts and emoji in a display name', function (string $displayName) {
    ['token' => $token] = provisional();

    $this->withToken($token)->postJson('/api/v1/auth/profile', [
        'username' => 'ravi_k', 'display_name' => $displayName,
    ])
        ->assertOk()
        ->assertJsonPath('user.display_name', $displayName);
})->with(['रवि कुलकर्णी', '朝倉 涼', 'Ravi 😀', 'Ægir Þórsson']);

it('leaves the account unchanged when only the username fails, and retries cleanly', function () {
    ['token' => $token, 'user' => $user] = provisional();

    $this->withToken($token)->postJson('/api/v1/auth/profile', [
        'username' => '1bad', 'display_name' => 'Ravi Kulkarni',
    ])->assertStatus(422);

    $user->refresh();
    expect($user->username)->toBeNull()->and($user->display_name)->toBeNull();

    $this->withToken($token)->postJson('/api/v1/auth/profile', [
        'username' => 'ravi_k', 'display_name' => 'Ravi Kulkarni',
    ])->assertOk();
});

it('names every missing field', function () {
    ['token' => $token] = provisional();

    $this->withToken($token)->postJson('/api/v1/auth/profile', [])
        ->assertStatus(422)
        ->assertJsonStructure(['error' => ['fields' => ['username', 'display_name']]]);
});

it('refuses profile completion without a credential', function () {
    $this->postJson('/api/v1/auth/profile', ['username' => 'ravi_k', 'display_name' => 'Ravi'])
        ->assertStatus(401)
        ->assertJsonPath('error.code', 'unauthenticated');
});

it('permits duplicate display names', function () {
    ['token' => $a] = provisional('a@example.com');
    ['token' => $b] = provisional('b@example.com');

    $this->withToken($a)->postJson('/api/v1/auth/profile', ['username' => 'one', 'display_name' => 'Same'])->assertOk();
    $this->withToken($b)->postJson('/api/v1/auth/profile', ['username' => 'two', 'display_name' => 'Same'])->assertOk();
});
