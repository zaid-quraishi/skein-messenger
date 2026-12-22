<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;

it('holds no value that authenticates a request while a pairing awaits collection', function () {
    ['token' => $phone] = signIn();

    $session = pairingOpen()->assertOk()->json();
    pairingConfirm($phone, $session['code'])->assertNoContent();

    $row = DB::table('pairing_codes')->first();
    $deviceId = (int) DB::table('devices')->where('platform', 'web')->value('id');

    expect($row->confirmed_at)->not->toBeNull()
        ->and($row->consumed_at)->toBeNull()
        // The device exists and holds NO credential.
        ->and(DB::table('personal_access_tokens')->where('device_id', $deviceId)->count())->toBe(0);

    /*
     * Every column of the row, presented as a bearer token. None of them authenticates --
     * including the two hash columns, which is the point: `code_hash` and `secret_hash` are
     * not merely useless as credentials, they are useless as the VALUES they hash, because a
     * database read must not yield either.
     */
    foreach ((array) $row as $column => $value) {
        if (! is_string($value) || $value === '') {
            continue;
        }

        $this->withToken($value)->getJson('/api/v1/devices')
            ->assertStatus(401)
            ->assertJsonPath('error.code', 'unauthenticated');
    }

    // And the values that WERE handed out are not recoverable from it either.
    $stored = implode('|', array_map(fn ($v) => is_scalar($v) ? (string) $v : '', (array) $row));

    expect($stored)->not->toContain($session['code'])
        ->and($stored)->not->toContain($session['secret']);
});

it('returns the credential only in the collection response, and never again', function () {
    ['token' => $phone] = signIn();

    $session = pairingOpen()->assertOk()->json();
    pairingConfirm($phone, $session['code'])->assertNoContent();

    $collected = pairingCollect($session['secret'])->assertOk();
    $token = (string) $collected->json('token');

    expect($token)->not->toBe('');

    // Nothing in the pairing row can produce it afterwards, and the row does not contain it.
    $row = DB::table('pairing_codes')->first();

    if ($row !== null) {
        expect(implode('|', array_map(fn ($v) => is_scalar($v) ? (string) $v : '', (array) $row)))->not->toContain($token);
    }

    // Sanctum stores the hash, never the value.
    $stored = DB::table('personal_access_tokens')
        ->where('device_id', $collected->json('device.id'))
        ->value('token');

    expect((string) $stored)->not->toContain($token)
        ->and((string) $stored)->not->toBe($token);

    // The one response that carried it is the only one that ever will.
    pairingCollect($session['secret'])->assertStatus(404)->assertJsonMissingPath('token');
});

/** The secret is returned exactly once. No other route of any kind answers it. */
it('never returns the pairing secret a second time', function () {
    ['token' => $phone] = signIn();

    $session = pairingOpen()->assertOk()->json();

    // A second establish is a DIFFERENT session, never a re-issue of this one.
    $second = pairingOpen()->assertOk()->json();

    expect($second['secret'])->not->toBe($session['secret'])
        ->and($second['code'])->not->toBe($session['code']);

    pairingConfirm($phone, $session['code'])->assertNoContent();

    $collected = pairingCollect($session['secret'])->assertOk();

    expect($collected->getContent())->not->toContain($session['secret']);
});
