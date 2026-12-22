<?php

declare(strict_types=1);

use Illuminate\Http\Request;
use Illuminate\Support\Facades\Route;

beforeEach(function () {
    Route::get('/__test/ip', fn (Request $r) => response()->json(['ip' => $r->ip()]));
});

it('reads the client address from X-Forwarded-For when the peer is the docker proxy', function () {
    $this->withServerVariables(['REMOTE_ADDR' => '10.0.1.52'])
        ->withHeader('X-Forwarded-For', '203.0.113.5')
        ->getJson('/__test/ip')
        ->assertOk()
        ->assertJsonPath('ip', '203.0.113.5');
});

it('ignores a spoofed X-Forwarded-For from a public peer', function () {
    $this->withServerVariables(['REMOTE_ADDR' => '198.51.100.7'])
        ->withHeader('X-Forwarded-For', '203.0.113.5')
        ->getJson('/__test/ip')
        ->assertOk()
        ->assertJsonPath('ip', '198.51.100.7');
});

it('takes the address the proxy appended, not one the client prepended', function () {
    $this->withServerVariables(['REMOTE_ADDR' => '172.18.0.3'])
        ->withHeader('X-Forwarded-For', '1.2.3.4, 203.0.113.9')
        ->getJson('/__test/ip')
        ->assertOk()
        ->assertJsonPath('ip', '203.0.113.9');
});

it('gives two clients behind the proxy separate auth-verify buckets', function () {
    $verify = fn (string $client) => $this->withServerVariables(['REMOTE_ADDR' => '10.0.1.52'])
        ->withHeader('X-Forwarded-For', $client)
        ->postJson('/api/v1/auth/verify', ['email' => 'nobody@example.com', 'code' => '000000']);

    for ($i = 0; $i < 30; $i++) {
        expect($verify('203.0.113.5')->status())->not->toBe(429);
    }

    expect($verify('203.0.113.5')->status())->toBe(429)
        // A different person behind the same proxy is not locked out.
        ->and($verify('198.51.100.20')->status())->not->toBe(429);
});

it('never takes the host or port from a forwarded header', function () {
    Route::get('/__test/root', fn (Request $r) => response()->json(['root' => $r->root()]));

    $this->withServerVariables(['REMOTE_ADDR' => '10.0.1.52'])
        ->withHeaders(['X-Forwarded-Host' => 'attacker.example', 'X-Forwarded-Port' => '8443', 'X-Forwarded-Proto' => 'https'])
        ->getJson('http://skein.example/__test/root')
        ->assertOk()
        ->assertJsonPath('root', 'https://skein.example');
});
