<?php

declare(strict_types=1);

use App\Actions\Pairing\PrunePairings;
use App\Support\PairingCode;
use Illuminate\Support\Facades\DB;
use Illuminate\Testing\TestResponse;

/** The response to a confirmation, reduced to everything a caller can observe. */
function pairingObservable(TestResponse $response): array
{
    $headers = $response->headers->all();

    unset($headers['date'], $headers['x-ratelimit-remaining']);

    return [
        'status' => $response->getStatusCode(),
        'body' => $response->getContent(),
        'headers' => $headers,
    ];
}

it('answers all six confirmation refusal causes identically', function () {
    ['token' => $phone] = signIn();

    $refusals = [];

    // 1. Never existed. A well-formed code over the right alphabet that names nothing, so this
    //    is not "malformed" wearing a disguise.
    $refusals['never existed'] = pairingObservable(pairingConfirm($phone, PairingCode::generate()));

    // 2. Expired.
    $expired = pairingOpen()->assertOk()->json();
    DB::table('pairing_codes')->update(['expires_at' => now()->subMinute()]);
    $refusals['expired'] = pairingObservable(pairingConfirm($phone, $expired['code']));
    DB::table('pairing_codes')->delete();

    // 3. Already confirmed.
    $confirmed = pairingOpen()->assertOk()->json();
    pairingConfirm($phone, $confirmed['code'])->assertNoContent();
    $refusals['already confirmed'] = pairingObservable(pairingConfirm($phone, $confirmed['code']));

    // 4. Already consumed.
    pairingCollect($confirmed['secret'])->assertOk();
    $refusals['already consumed'] = pairingObservable(pairingConfirm($phone, $confirmed['code']));
    DB::table('pairing_codes')->delete();

    // 5. Attempts exhausted.
    $exhausted = pairingOpen()->assertOk()->json();
    DB::table('pairing_codes')->update(['attempts_left' => 0]);
    $refusals['attempts exhausted'] = pairingObservable(pairingConfirm($phone, $exhausted['code']));

    // 6. Pruned. The row is gone but the code was real a moment ago, which is the case a caller
    //    could otherwise distinguish by timing their guess.
    $pruned = pairingOpen()->assertOk()->json();
    DB::table('pairing_codes')->update(['expires_at' => now()->subMinute()]);
    app(PrunePairings::class)->handle();
    $refusals['pruned'] = pairingObservable(pairingConfirm($phone, $pruned['code']));

    expect($refusals)->toHaveCount(6);

    $first = reset($refusals);

    foreach ($refusals as $cause => $observed) {
        expect($observed)->toBe($first, "refusal cause '{$cause}' is distinguishable");
    }

    // And the shared answer is the product's uniform envelope, with no new code invented for a
    // cause that must be indistinguishable from five others.
    expect($first['status'])->toBe(404)
        ->and(json_decode((string) $first['body'], true))
        ->toBe(['error' => ['code' => 'not_found', 'message' => 'Not found.']]);
});

/**
 * The collection route's own refusals collapse the same way. PENDING is the only distinction,
 * and it is one the holder of the secret is by construction entitled to.
 */
it('answers every uncollectable cause identically, distinguishing only pending', function () {
    ['token' => $phone] = signIn();

    $refusals = [];

    // Unknown secret.
    $refusals['unknown'] = pairingObservable(pairingCollect(PairingCode::generateSecret()));

    // Expired, never confirmed.
    $stale = pairingOpen()->assertOk()->json();
    DB::table('pairing_codes')->update(['expires_at' => now()->subMinute()]);
    $refusals['expired'] = pairingObservable(pairingCollect($stale['secret']));
    DB::table('pairing_codes')->delete();

    // Consumed.
    $spent = pairingOpen()->assertOk()->json();
    pairingConfirm($phone, $spent['code'])->assertNoContent();
    pairingCollect($spent['secret'])->assertOk();
    $refusals['consumed'] = pairingObservable(pairingCollect($spent['secret']));

    // Revoked before collection.
    $revoked = pairingOpen()->assertOk()->json();
    pairingConfirm($phone, $revoked['code'])->assertNoContent();
    $deviceId = (int) DB::table('devices')->where('platform', 'web')->orderByDesc('id')->value('id');
    $this->withToken($phone)->deleteJson("/api/v1/devices/{$deviceId}")->assertNoContent();
    $refusals['revoked'] = pairingObservable(pairingCollect($revoked['secret']));

    $first = reset($refusals);

    foreach ($refusals as $cause => $observed) {
        expect($observed)->toBe($first, "collection refusal cause '{$cause}' is distinguishable");
    }

    expect($first['status'])->toBe(404);

    // Pending is the one thing said out loud, and it says nothing else.
    $waiting = pairingOpen()->assertOk()->json();

    pairingCollect($waiting['secret'])->assertOk()
        ->assertExactJson(['status' => 'pending']);
});
