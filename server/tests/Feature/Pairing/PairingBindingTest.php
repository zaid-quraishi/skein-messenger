<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;

it('refuses to collect against the code, and the secret still collects afterwards', function () {
    ['token' => $phone] = signIn();

    $session = pairingOpen()->assertOk()->json();
    pairingConfirm($phone, $session['code'])->assertNoContent();

    // The photographed value, presented where only the secret is accepted.
    pairingCollect($session['code'])
        ->assertStatus(404)
        ->assertJsonPath('error.code', 'not_found')
        ->assertJsonMissingPath('token');

    // The session is untouched: its own client still collects.
    pairingCollect($session['secret'])->assertOk()->assertJsonPath('status', 'linked');
});

it('refuses a secret belonging to a different session, and neither session is consumed', function () {
    ['token' => $phone] = signIn();

    $mine = pairingOpen('My laptop')->assertOk()->json();
    $theirs = pairingOpen('Their laptop')->assertOk()->json();

    pairingConfirm($phone, $mine['code'])->assertNoContent();

    // A live secret -- just not this session's.
    pairingCollect($theirs['secret'])
        ->assertOk()
        ->assertJsonPath('status', 'pending')
        ->assertJsonMissingPath('token');

    // The confirmed session was not consumed by the wrong secret.
    expect(pairingCollect($mine['secret'])->assertOk()->json('device.name'))->toBe('My laptop');

    // And the other session is still its own: confirmable, then collectable.
    pairingConfirm($phone, $theirs['code'])->assertNoContent();
    expect(pairingCollect($theirs['secret'])->assertOk()->json('device.name'))->toBe('Their laptop');
});

it('refuses to confirm against the secret, and the code still confirms afterwards', function () {
    ['token' => $phone] = signIn();

    $session = pairingOpen()->assertOk()->json();

    // The collection credential, presented where only the code is accepted.
    pairingConfirm($phone, $session['secret'])
        ->assertStatus(404)
        ->assertJsonPath('error.code', 'not_found');

    // Nothing was created by the refusal, and the session is intact.
    expect(DB::table('devices')->where('platform', 'web')->count())->toBe(0);

    pairingConfirm($phone, $session['code'])->assertNoContent();
    pairingCollect($session['secret'])->assertOk()->assertJsonPath('status', 'linked');
});

it('collects nothing without a secret at all', function () {
    ['token' => $phone] = signIn();

    $session = pairingOpen()->assertOk()->json();
    pairingConfirm($phone, $session['code'])->assertNoContent();

    // No header is not a distinct failure: it names no session, and neither does a wrong one.
    $this->getJson('/api/v1/link')->assertStatus(404)->assertJsonPath('error.code', 'not_found');
    pairingCollect('')->assertStatus(404)->assertJsonPath('error.code', 'not_found');

    pairingCollect($session['secret'])->assertOk()->assertJsonPath('status', 'linked');
});

/**
 * The paired client receives its own credential and nothing else: no email, no login code, and
 * no other device's token.
 */
it('discloses no account credential to the paired client', function () {
    ['token' => $phone] = signIn('ravi@example.com', 'ravi_k');

    $session = pairingOpen()->assertOk()->json();
    pairingConfirm($phone, $session['code'])->assertNoContent();

    $collected = pairingCollect($session['secret'])->assertOk();

    $body = $collected->getContent();

    expect($body)->not->toContain('ravi@example.com')
        ->and($body)->not->toContain($phone)
        ->and($collected->json('user'))->not->toHaveKey('email')
        ->and($collected->json())->not->toHaveKey('code');

    // The confirming device's own credential still works and is unchanged.
    $this->withToken($phone)->getJson('/api/v1/devices')->assertOk();
});
