<?php

declare(strict_types=1);

use App\Models\User;
use Illuminate\Support\Facades\DB;
use Illuminate\Testing\TestResponse;

/*
 * PATCH /me/profile — the one profile edit (display name), and the propagation property that
 * makes it free: the write bumps `users.updated_at`, so the conversation delta's
 * referenced-users clause redelivers the profile to every device that renders it, with no new
 * frame and no fan-out job.
 */

function patchProfile(string $token, array $body): TestResponse
{
    return test()->withToken($token)->patchJson('/api/v1/me/profile', $body);
}

it('updates the display name and returns the presented user', function () {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');

    patchProfile($token, ['display_name' => 'Asha R.'])
        ->assertOk()
        ->assertJsonPath('user.display_name', 'Asha R.')
        ->assertJsonPath('user.username', 'asha');

    expect(User::query()->findOrFail($user->id)->display_name)->toBe('Asha R.');
});

it('bumps updated_at so the delta redelivers the profile', function () {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');
    // The write uses the DATABASE clock (`now()`), which Carbon's travel() cannot move — so
    // the fixture rewinds the row instead and asserts the write pulled it forward.
    DB::update(
        "UPDATE users SET updated_at = now() - interval '1 hour' WHERE id = :id",
        ['id' => $user->id],
    );
    $before = User::query()->findOrFail($user->id)->updated_at;

    patchProfile($token, ['display_name' => 'New Name'])->assertOk();

    expect(User::query()->findOrFail($user->id)->updated_at->greaterThan($before))->toBeTrue();
});

it('normalises surrounding whitespace like CompleteProfile does', function () {
    ['token' => $token] = signIn('asha@example.com', 'asha');

    patchProfile($token, ['display_name' => '  Asha  '])
        ->assertOk()
        ->assertJsonPath('user.display_name', 'Asha');
});

it('refuses a zero-width impersonation name with the standard validation shape', function () {
    ['token' => $token] = signIn('asha@example.com', 'asha');

    patchProfile($token, ['display_name' => "As\u{200B}ha"])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');
});

it('refuses an over-length name', function () {
    ['token' => $token] = signIn('asha@example.com', 'asha');

    patchProfile($token, ['display_name' => str_repeat('a', 51)])->assertStatus(422);
});

it('never touches the username', function () {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');

    patchProfile($token, ['display_name' => 'Renamed'])->assertOk();

    expect(User::query()->findOrFail($user->id)->username)->toBe('asha');
});
