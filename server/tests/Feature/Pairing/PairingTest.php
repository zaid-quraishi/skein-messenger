<?php

declare(strict_types=1);

use App\Support\PairingCode;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;

it('establishes, confirms, and collects a credential that authenticates', function () {
    ['token' => $phone, 'user' => $user] = signIn();

    // 1. Establish. No credential, no account state read, no device created.
    $session = pairingOpen('Chrome on Windows')->assertOk()->json();

    expect($session)->toHaveKeys(['code', 'secret', 'expires_at'])
        ->and($session['code'])->toHaveLength(PairingCode::LENGTH)
        ->and(DB::table('devices')->where('user_id', $user->id)->count())->toBe(1);

    // 2. Confirm, from the phone, with the CODE. A device appears; nothing is minted.
    pairingConfirm($phone, $session['code'])->assertNoContent();

    $paired = DB::table('devices')->where('user_id', $user->id)->where('platform', 'web')->first();

    expect($paired)->not->toBeNull()
        ->and($paired->name)->toBe('Chrome on Windows')
        ->and($paired->revoked_at)->toBeNull()
        ->and(DB::table('personal_access_tokens')->where('device_id', $paired->id)->count())->toBe(0);

    // 3. Collect, from the establishing client, with the SECRET.
    $collected = pairingCollect($session['secret'])->assertOk()->json();

    expect($collected['status'])->toBe('linked')
        ->and($collected['device']['id'])->toBe((int) $paired->id)
        ->and($collected['device']['platform'])->toBe('web')
        ->and($collected['device']['current'])->toBeTrue()
        ->and($collected['user']['id'])->toBe((int) $user->id);

    // 4. The credential is a working one, on an ordinary authenticated route, and it is the
    //    PAIRED device that it authenticates as. (No positional assertion: both devices were
    //    written inside one transaction, so they share `last_seen_at` and `created_at` to the
    //    microsecond and the listing's ordering has nothing to sort on.)
    $listing = $this->withToken($collected['token'])->getJson('/api/v1/devices')
        ->assertOk()
        ->json('devices');

    expect(array_column($listing, 'id'))->toContain((int) $paired->id)
        ->and(array_column(array_filter($listing, fn ($d) => $d['current']), 'id'))
        ->toBe([(int) $paired->id]);
});

/**
 * The expiry is the TTL and not something longer, asserted against the config rather than
 * against a literal so the two cannot drift.
 */
it('returns an expiry no more than the configured TTL in the future', function () {
    $before = now();

    $session = pairingOpen()->assertOk()->json();

    $ttl = (int) config('skein.pairing.code_ttl');

    expect($ttl)->toBe(120)
        ->and(CarbonImmutable::parse($session['expires_at'])->timestamp)
        ->toBeLessThanOrEqual($before->addSeconds($ttl + 1)->timestamp);
});

/**
 * The code is transcription-safe by CONSTRUCTION rather than by inspection of one sample: the
 * alphabet contains no member of a commonly-confused pair, so no generated code can.
 */
it('generates codes over an alphabet with no commonly-confused pair', function () {
    foreach (['I', 'L', 'O', 'U'] as $excluded) {
        expect(PairingCode::ALPHABET)->not->toContain($excluded);
    }

    for ($i = 0; $i < 50; $i++) {
        $code = PairingCode::generate();

        expect($code)->toHaveLength(PairingCode::LENGTH)
            ->and(strspn($code, PairingCode::ALPHABET))->toBe(PairingCode::LENGTH);
    }
});

/**
 * The other half of transcription safety: a person who writes down what the alphabet cannot
 * contain still confirms. Crockford's own reading rule.
 */
it('accepts a code transcribed with confusable characters, grouping and whitespace', function () {
    ['token' => $phone] = signIn();

    $session = pairingOpen()->assertOk()->json();

    // Present the code the way a person might have written it back: grouped, lower-cased,
    // padded, and with 0 and 1 typed as O and l.
    $typed = ' '.strtolower(substr($session['code'], 0, 4)).'-'
        .strtolower(strtr(substr($session['code'], 4), ['0' => 'o', '1' => 'l']))."\n";

    pairingConfirm($phone, $typed)->assertNoContent();

    pairingCollect($session['secret'])->assertOk()->assertJsonPath('status', 'linked');
});

/**
 * The name bound and the name default are the verification path's, applied by the one method
 * that applies them for both creation causes.
 */
it('bounds and defaults the proposed device name exactly as verification does', function () {
    ['token' => $phone] = signIn();

    // Over the bound: a 422, never a truncation, exactly as `device.name` is.
    pairingOpen(str_repeat('x', 65))->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');

    // Blank: the same non-empty default a blank verification name gets.
    $session = pairingOpen('   ')->assertOk()->json();
    pairingConfirm($phone, $session['code'])->assertNoContent();

    expect(pairingCollect($session['secret'])->assertOk()->json('device.name'))->toBe('Unnamed device');
});

/**
 * Confirmation is authorised by a LIVE device's credential and by nothing else. Both refusals
 * happen before the action is reached -- the route sits inside `auth:sanctum` and
 * `device.active`, and a revoked device has no token row at all -- so this asserts the
 * placement rather than a check somebody wrote.
 */
it('refuses a confirmation with no credential, and one from a revoked device', function () {
    ['token' => $phone, 'device_id' => $phoneId] = signIn();

    $unauthenticated = pairingOpen()->assertOk()->json();

    // `withToken()` mutates the test's DEFAULT headers, so `signIn()` leaves an Authorization
    // header behind on this instance. Flush it, or "no credential" silently means "the phone's
    // credential" and this test passes for the wrong reason -- which is exactly what it did
    // before the flush was added.
    $this->flushHeaders();

    $this->postJson('/api/v1/devices/link', ['code' => $unauthenticated['code']])
        ->assertStatus(401)
        ->assertJsonPath('error.code', 'unauthenticated');

    expect(DB::table('devices')->where('platform', 'web')->count())->toBe(0);

    // Revoke the confirming device, then try again with its now-dead token.
    $this->withToken($phone)->deleteJson("/api/v1/devices/{$phoneId}")->assertNoContent();

    pairingConfirm($phone, $unauthenticated['code'])
        ->assertStatus(401)
        ->assertJsonPath('error.code', 'unauthenticated');

    expect(DB::table('devices')->where('platform', 'web')->count())->toBe(0)
        ->and(DB::table('pairing_codes')->whereNotNull('confirmed_at')->count())->toBe(0);
});

/**
 * Establishment reads no account state, so its response cannot become an enumeration oracle --
 * there is nothing in it to enumerate.
 */
it('answers establishment identically whatever accounts exist', function () {
    $cold = pairingOpen()->assertOk();

    signIn();

    $warm = pairingOpen()->assertOk();

    expect(array_keys($cold->json()))->toBe(array_keys($warm->json()))
        ->and($cold->json())->not->toHaveKey('user')
        ->and($cold->json())->not->toHaveKey('user_id')
        ->and($warm->json())->not->toHaveKey('user_id');
});
