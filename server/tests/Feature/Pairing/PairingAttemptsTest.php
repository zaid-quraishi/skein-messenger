<?php

declare(strict_types=1);

use App\Support\PairingCode;
use Illuminate\Support\Facades\DB;

it('decrements the session that an unsuccessful confirmation named', function () {
    ['token' => $phone] = signIn();

    $session = pairingOpen()->assertOk()->json();

    $max = (int) config('skein.pairing.max_attempts');

    expect((int) DB::table('pairing_codes')->value('attempts_left'))->toBe($max);

    pairingConfirm($phone, $session['code'])->assertNoContent();

    // Confirmed, and still carrying its full budget: a SUCCESS charges nothing.
    expect((int) DB::table('pairing_codes')->value('attempts_left'))->toBe($max);

    // Every further attempt against that session is charged to it.
    for ($spent = 1; $spent <= 3; $spent++) {
        pairingConfirm($phone, $session['code'])->assertStatus(404);

        expect((int) DB::table('pairing_codes')->value('attempts_left'))->toBe($max - $spent);
    }
});

it('charges nothing to any session for a code that names none', function () {
    ['token' => $phone] = signIn();

    pairingOpen()->assertOk();

    $before = (int) DB::table('pairing_codes')->value('attempts_left');

    pairingConfirm($phone, PairingCode::generate())->assertStatus(404);
    pairingConfirm($phone, 'not-a-code')->assertStatus(404);

    expect((int) DB::table('pairing_codes')->value('attempts_left'))->toBe($before);
});

it('stops being confirmable at zero, and the correct code is refused identically', function () {
    ['token' => $phone] = signIn();

    $session = pairingOpen()->assertOk()->json();

    // A live, unconfirmed, unexpired session with its budget spent. Driven directly because
    // the ONLY way an unconfirmed session refuses a correct code is exhaustion -- which is
    // precisely the state under test.
    DB::table('pairing_codes')->update(['attempts_left' => 0]);

    $refused = pairingConfirm($phone, $session['code']);

    $refused->assertStatus(404)->assertJsonPath('error.code', 'not_found');

    expect(DB::table('devices')->where('platform', 'web')->count())->toBe(0)
        // Dead means dead: the floor holds and the column never goes negative.
        ->and((int) DB::table('pairing_codes')->value('attempts_left'))->toBe(0);

    // And a session that died this way collects nothing either -- it never confirmed, so it is
    // not pending and it is not linked.
    pairingCollect($session['secret'])->assertStatus(404)->assertJsonPath('error.code', 'not_found');
});

it('bounds the confirmation route by user, which is what bounds guessing at the space', function () {
    ['token' => $phone] = signIn();

    // Ten a minute, per the `link-confirm` limiter. The eleventh is refused with the product's
    // uniform 429 and a Retry-After, not with a pairing failure -- so exhausting the limiter
    // is distinguishable from exhausting a session, which is correct: one is about the actor,
    // the other about a code.
    for ($i = 0; $i < 10; $i++) {
        pairingConfirm($phone, PairingCode::generate())->assertStatus(404);
    }

    pairingConfirm($phone, PairingCode::generate())
        ->assertStatus(429)
        ->assertJsonPath('error.code', 'rate_limited')
        ->assertHeader('Retry-After');
});
