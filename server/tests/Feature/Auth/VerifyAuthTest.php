<?php

declare(strict_types=1);

use App\Models\Device;
use App\Models\User;
use Illuminate\Support\Facades\DB;

function verify(string $email, string $code, array $device = ['name' => 'Pixel 8', 'platform' => 'android'])
{
    return test()->postJson('/api/v1/auth/verify', [
        'email' => $email,
        'code' => $code,
        'device' => $device,
    ]);
}

it('creates a provisional account on first verification', function () {
    $code = issueCode('new@example.com');

    $response = verify('new@example.com', $code);

    $response->assertOk()
        ->assertJsonPath('needs_profile', true)
        ->assertJsonStructure(['token', 'device' => ['id', 'name', 'platform']])
        ->assertJsonMissingPath('user');

    $user = User::query()->firstOrFail();

    expect($user->email)->toBe('new@example.com')
        ->and($user->username)->toBeNull()
        ->and($user->display_name)->toBeNull();

    $device = Device::query()->firstOrFail();

    expect($device->revoked_at)->toBeNull()
        ->and($device->last_seen_at->equalTo($device->created_at))->toBeTrue();

    expect(DB::table('personal_access_tokens')->where('device_id', $device->id)->count())->toBe(1);
});

it('returns the user and no needs_profile for a complete account', function () {
    signIn('ravi@example.com', 'ravi_k');

    $code = issueCode('ravi@example.com');

    verify('ravi@example.com', $code)
        ->assertOk()
        ->assertJsonPath('user.username', 'ravi_k')
        ->assertJsonMissingPath('needs_profile');

    expect(User::query()->count())->toBe(1);
});

it('resumes a provisional account rather than duplicating it', function () {
    verify('new@example.com', issueCode('new@example.com'))->assertOk();
    verify('NEW@example.com', issueCode('new@example.com'))->assertOk()->assertJsonPath('needs_profile', true);

    expect(User::query()->count())->toBe(1);
});

it('never returns a push token or a raw token from a read path', function () {
    $response = verify('new@example.com', issueCode('new@example.com'), [
        'name' => 'Pixel 8', 'platform' => 'android', 'push_token' => 'fcm-abc',
    ]);

    $response->assertOk();
    expect($response->json('device'))->not->toHaveKey('push_token');
    expect(Device::query()->firstOrFail()->push_token)->toBe('fcm-abc');
});

it('rejects an incorrect code with 401 and decrements the attempt budget', function () {
    issueCode('person@example.com');

    verify('person@example.com', '000001')
        ->assertStatus(401)
        ->assertJsonPath('error.code', 'invalid_code');

    expect(DB::table('auth_codes')->where('email', 'person@example.com')->value('attempts_left'))->toBe(4);
    expect(DB::table('auth_events')->where('outcome', 'verify_failed')->count())->toBe(1);
});

it('touches no counter when there is no outstanding code', function () {
    verify('stranger@example.com', '123456')
        ->assertStatus(401)
        ->assertJsonPath('error.code', 'invalid_code');

    expect(DB::table('auth_codes')->count())->toBe(0);
});

it('cannot reuse a consumed code', function () {
    $code = issueCode('person@example.com');

    verify('person@example.com', $code)->assertOk();
    verify('person@example.com', $code)->assertStatus(401)->assertJsonPath('error.code', 'invalid_code');
});

it('refuses an expired code identically to an incorrect one', function () {
    issueCode('person@example.com');
    DB::table('auth_codes')->where('email', 'person@example.com')->update(['expires_at' => justExpired()]);

    verify('person@example.com', '123456')->assertStatus(401)->assertJsonPath('error.code', 'invalid_code');
});

it('locks the address after five failures and then answers 423 with retry timing', function () {
    $code = issueCode('person@example.com');
    $wrong = $code === '000000' ? '111111' : '000000';

    foreach (range(1, 5) as $attempt) {
        verify('person@example.com', $wrong)
            ->assertStatus(401)
            ->assertJsonPath('error.code', 'invalid_code');
    }

    // The outstanding code is invalidated by the fifth failure.
    expect(DB::table('auth_codes')->where('email', 'person@example.com')->value('code_hash'))->toBeNull();
    expect(DB::table('auth_events')->where('outcome', 'locked_out')->count())->toBe(1);

    $locked = verify('person@example.com', $code);

    $locked->assertStatus(423)
        ->assertJsonPath('error.code', 'account_locked')
        ->assertHeader('Retry-After');

    expect($locked->json('error.retry_after'))->toBeGreaterThan(0)
        ->and((string) $locked->json('error.retry_after'))->toBe($locked->headers->get('Retry-After'));
});

it('keeps a lockout scoped to one address', function () {
    DB::table('auth_codes')->insert([
        'email' => 'locked@example.com',
        'expires_at' => now()->subMinute(),
        'attempts_left' => 0,
        'locked_until' => now()->addMinutes(15),
    ]);

    verify('locked@example.com', '123456')->assertStatus(423);
    verify('other@example.com', issueCode('other@example.com'))->assertOk();
});

it('rejects a malformed code with 422 and increments nothing', function (string $code) {
    issueCode('person@example.com');

    verify('person@example.com', $code)
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');

    expect(DB::table('auth_codes')->where('email', 'person@example.com')->value('attempts_left'))->toBe(5);
})->with(['12345', '1234567', 'abcdef', '', '12 456']);

it('rejects a missing or invalid device without consuming the code', function (mixed $device) {
    $code = issueCode('person@example.com');

    test()->postJson('/api/v1/auth/verify', array_filter([
        'email' => 'person@example.com',
        'code' => $code,
        'device' => $device,
    ], fn ($v) => $v !== null))
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');

    // The code survives for its remaining lifetime.
    verify('person@example.com', $code)->assertOk();
})->with([
    'absent' => [null],
    'not an object' => ['not-a-device'],
    'web platform' => [['platform' => 'web']],
    'no platform' => [['name' => 'Pixel']],
    'unknown platform' => [['name' => 'Pixel', 'platform' => 'ios']],
]);

it('records verify_ok on success', function () {
    verify('person@example.com', issueCode('person@example.com'))->assertOk();

    expect(DB::table('auth_events')->where('outcome', 'verify_ok')->count())->toBe(1);
});

it('rejects a device name over sixty-four characters', function () {
    $code = issueCode('person@example.com');

    verify('person@example.com', $code, ['name' => str_repeat('a', 65), 'platform' => 'android'])
        ->assertStatus(422);
});

it('applies a default name when the submitted name is blank', function () {
    verify('person@example.com', issueCode('person@example.com'), ['name' => '  ', 'platform' => 'android'])
        ->assertOk();

    expect(Device::query()->firstOrFail()->name)->not->toBe('');
});
