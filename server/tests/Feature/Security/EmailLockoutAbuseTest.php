<?php

declare(strict_types=1);

use App\Jobs\SendAuthCodeEmail;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;

/** Prefixed: VerifyAuthTest's own `verify()` is not visible under --parallel. */
function lockoutVerify(string $email, string $code)
{
    return test()->postJson('/api/v1/auth/verify', [
        'email' => $email,
        'code' => $code,
        'device' => ['name' => 'Pixel 8', 'platform' => 'android'],
    ]);
}

it('lets the owner get a fresh code after a stranger burned theirs', function () {
    $code = issueCode('victim@example.com');
    $wrong = $code === '000000' ? '111111' : '000000';

    foreach (range(1, 5) as $attempt) {
        lockoutVerify('victim@example.com', $wrong)->assertStatus(401);
    }
    lockoutVerify('victim@example.com', $code)->assertStatus(423);

    Queue::fake();
    $this->postJson('/api/v1/auth/start', ['email' => 'victim@example.com'])->assertStatus(202);
    Queue::assertPushed(SendAuthCodeEmail::class);

    $row = DB::table('auth_codes')->where('email', 'victim@example.com')->first();
    expect($row->code_hash)->not->toBeNull()
        ->and($row->locked_until)->toBeNull();

    // And the newest code signs in.
    lockoutVerify('victim@example.com', issueCode('victim@example.com'))->assertOk();
});

/** One `auth/start` from a client address, through the trusted proxy. */
function lockoutStart(string $email, string $client)
{
    return test()->withServerVariables(['REMOTE_ADDR' => '10.0.1.52'])
        ->withHeader('X-Forwarded-For', $client)
        ->postJson('/api/v1/auth/start', ['email' => $email]);
}

it('does not let one stranger spend the owner\'s code allowance', function () {
    Queue::fake();

    foreach (range(1, 5) as $minute) {
        lockoutStart('victim@example.com', '203.0.113.5')->assertStatus(202);
        $this->travel(61)->seconds();
    }
    lockoutStart('victim@example.com', '203.0.113.5')->assertStatus(429);

    lockoutStart('victim@example.com', '198.51.100.20')->assertStatus(202);
});

it('still caps the codes one address can be sent, whoever asks', function () {
    Queue::fake();

    foreach (range(1, 15) as $client) {
        lockoutStart('victim@example.com', "203.0.113.{$client}")->assertStatus(202);
    }

    lockoutStart('victim@example.com', '203.0.113.99')->assertStatus(429);
    Queue::assertPushed(SendAuthCodeEmail::class, 15);
});

/*
| One IPv6 subscriber owns a whole /64. Counted by single address, each limit above could be
| spent again from the next one, for ever.
*/
it('counts a whole IPv6 /64 as one client', function () {
    Queue::fake();

    lockoutStart('victim@example.com', '2001:db8:1:2::1')->assertStatus(202);
    lockoutStart('victim@example.com', '2001:db8:1:2:aaaa:bbbb:cccc:dddd')->assertStatus(429);
    lockoutStart('victim@example.com', '2001:db8:1:3::1')->assertStatus(202);

    // An IPv4 client behind an IPv6 socket is still itself, not a shared `::/64`.
    lockoutStart('victim@example.com', '::ffff:203.0.113.7')->assertStatus(202);
    lockoutStart('victim@example.com', '::ffff:203.0.113.8')->assertStatus(202);
    lockoutStart('victim@example.com', '203.0.113.8')->assertStatus(429);
});
