<?php

declare(strict_types=1);

use App\Jobs\SendAuthCodeEmail;
use App\Models\User;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;

it('accepts a code request for an unregistered address without creating an account', function () {
    Queue::fake();

    $this->postJson('/api/v1/auth/start', ['email' => 'nobody@example.com'])
        ->assertStatus(202)
        ->assertNoContent(202);

    Queue::assertPushed(SendAuthCodeEmail::class);

    expect(User::query()->count())->toBe(0)
        ->and(DB::table('auth_codes')->where('email', 'nobody@example.com')->exists())->toBeTrue();
});

it('answers identically for a registered and an unregistered address', function () {
    Queue::fake();
    User::query()->create(['email' => 'known@example.com', 'username' => 'known', 'display_name' => 'Known']);

    $registered = $this->postJson('/api/v1/auth/start', ['email' => 'known@example.com']);
    $unregistered = $this->postJson('/api/v1/auth/start', ['email' => 'unknown@example.com']);

    expect($registered->status())->toBe($unregistered->status())
        ->and($registered->getContent())->toBe($unregistered->getContent())
        ->and($registered->getContent())->toBe('');
});

it('normalises the address before storing or keying anything', function () {
    Queue::fake();

    $this->postJson('/api/v1/auth/start', ['email' => '  Person@Example.COM  '])->assertStatus(202);

    expect(DB::table('auth_codes')->where('email', 'person@example.com')->exists())->toBeTrue();
});

it('treats subaddressing as a distinct identity', function () {
    Queue::fake();

    $this->postJson('/api/v1/auth/start', ['email' => 'person+tag@example.com'])->assertStatus(202);
    $this->postJson('/api/v1/auth/start', ['email' => 'person@example.com'])->assertStatus(202);

    expect(DB::table('auth_codes')->count())->toBe(2);
});

it('rejects a malformed address with 422 naming email', function (string $email) {
    Queue::fake();

    $this->postJson('/api/v1/auth/start', ['email' => $email])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonStructure(['error' => ['code', 'message', 'fields' => ['email']]]);

    Queue::assertNothingPushed();
    expect(DB::table('auth_codes')->count())->toBe(0);
})->with(['not-an-email', 'a@@b.com', '', 'x@']);

it('rejects a missing email field', function () {
    Queue::fake();

    $this->postJson('/api/v1/auth/start', [])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonStructure(['error' => ['fields' => ['email']]]);
});

it('throttles a second request for the same address within a minute', function () {
    Queue::fake();

    $this->postJson('/api/v1/auth/start', ['email' => 'person@example.com'])->assertStatus(202);

    $second = $this->postJson('/api/v1/auth/start', ['email' => 'PERSON@example.com']);

    $second->assertStatus(429)
        ->assertJsonPath('error.code', 'rate_limited')
        ->assertHeader('Retry-After');

    expect($second->json('error.retry_after'))->toBeGreaterThan(0);
    Queue::assertPushed(SendAuthCodeEmail::class, 1);
});

it('records a code_requested audit row carrying the normalised address and the client ip', function () {
    Queue::fake();

    $this->postJson('/api/v1/auth/start', ['email' => 'Person@Example.com'])->assertStatus(202);

    $event = DB::table('auth_events')->where('outcome', 'code_requested')->first();

    expect($event)->not->toBeNull()
        ->and($event->email)->toBe('person@example.com')
        ->and($event->ip)->not->toBeNull();
});

it('issues a fresh code and clears the lockout when the address is locked out', function () {
    Queue::fake();

    DB::table('auth_codes')->insert([
        'email' => 'locked@example.com',
        'code_hash' => null,
        'expires_at' => now()->subMinute(),
        'attempts_left' => 0,
        'locked_until' => now()->addMinutes(15),
        'issued_at' => now()->subMinutes(5),
    ]);

    $this->postJson('/api/v1/auth/start', ['email' => 'locked@example.com'])->assertStatus(202);

    Queue::assertPushed(SendAuthCodeEmail::class);

    $row = DB::table('auth_codes')->where('email', 'locked@example.com')->first();

    expect($row->code_hash)->not->toBeNull()
        ->and($row->locked_until)->toBeNull()
        ->and($row->attempts_left)->toBe((int) config('skein.auth.max_attempts'));
});

it('supersedes an outstanding code when a new one is issued', function () {
    $first = issueCode('person@example.com');
    $second = issueCode('person@example.com');

    expect($first)->not->toBe($second);

    $this->postJson('/api/v1/auth/verify', [
        'email' => 'person@example.com',
        'code' => $first,
        'device' => ['name' => 'Pixel', 'platform' => 'android'],
    ])->assertStatus(401)->assertJsonPath('error.code', 'invalid_code');
});

it('generates six decimal digits preserving leading zeros', function () {
    $codes = collect(range(1, 60))->map(fn (int $i) => issueCode("u{$i}@example.com"));

    $codes->each(function (string $code) {
        expect($code)->toHaveLength(6)->toMatch('/^[0-9]{6}$/');
    });
});
