<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Route;
use Illuminate\Testing\TestResponse;

/**
 * `POST /auth/verify`, the only door the PIN guards.
 *
 * `$pin` is omitted from the payload when null rather than sent as null, because that is what
 * a client with no PIN actually puts on the wire; the empty-string case is submitted
 * explicitly where it is under test.
 *
 * @param  array{name: string, platform: string}  $device
 */
function tspVerify(
    string $email,
    string $code,
    ?string $pin = null,
    array $device = ['name' => 'Pixel 8', 'platform' => 'android'],
): TestResponse {
    return test()->postJson('/api/v1/auth/verify', array_merge([
        'email' => $email,
        'code' => $code,
        'device' => $device,
    ], $pin === null ? [] : ['pin' => $pin]));
}

/**
 * `PUT /me/pin`.
 *
 * `$pin` is `mixed` rather than `string` for `react()`'s reason: half of what this helper
 * exists to submit is not a PIN at all. A JSON number, a null and a five-digit string are all
 * requests `ManagePin::arm` must refuse over HTTP, and a typed parameter would refuse them in
 * PHP instead -- which would test the helper.
 */
function tspArm(string $token, mixed $pin): TestResponse
{
    return test()->withToken($token)->putJson('/api/v1/me/pin', ['pin' => $pin]);
}

/** `DELETE /me/pin` -- disarm, idempotent, and it cannot fail. */
function tspDisarm(string $token): TestResponse
{
    return test()->withToken($token)->deleteJson('/api/v1/me/pin');
}

/**
 * `GET /me/pin` -- the WHOLE decoded body, not a path out of it. Every assertion here compares
 * the entire object, because "never returns the value" is a claim about what is absent and a
 * path assertion cannot make it.
 *
 * @return array<string, mixed>
 */
function tspRead(string $token): array
{
    return test()->withToken($token)->getJson('/api/v1/me/pin')->assertOk()->json();
}

/**
 * The three PIN columns of one account, typed. `armed` rather than the hash itself in the
 * common case: no assertion in this file wants the digest, only whether one exists.
 *
 * @return array{armed: bool, attempts: int, locked: ?string}
 */
function tspPinRow(int $userId): array
{
    $row = DB::selectOne(
        'SELECT pin_hash, pin_attempts_left, pin_locked_until FROM users WHERE id = ?',
        [$userId],
    );

    return [
        'armed' => $row->pin_hash !== null,
        'attempts' => (int) $row->pin_attempts_left,
        'locked' => $row->pin_locked_until === null ? null : (string) $row->pin_locked_until,
    ];
}

/** The stored digest, for the assertions that need to prove it did NOT change. */
function tspHash(int $userId): ?string
{
    $value = DB::scalar('SELECT pin_hash FROM users WHERE id = ?', [$userId]);

    return $value === null ? null : (string) $value;
}

/**
 * The outstanding code row for an address -- consumption, survival and the CODE budget, which
 * is the one a PIN failure must never charge.
 *
 * @return array{consumed: bool, alive: bool, attempts: int}
 */
function tspCodeRow(string $email): array
{
    $row = DB::selectOne(
        'SELECT consumed_at, code_hash, attempts_left FROM auth_codes WHERE email = ?',
        [$email],
    );

    return [
        'consumed' => $row->consumed_at !== null,
        'alive' => $row->code_hash !== null,
        'attempts' => (int) $row->attempts_left,
    ];
}

/** A code that is definitely not the one outstanding, whatever the CSPRNG chose. */
function tspWrongCode(string $code): string
{
    return $code === '000000' ? '111111' : '000000';
}

it('arms, reports, changes and disarms the PIN, and refuses anything that is not six ASCII digits', function () {
    ['token' => $ravi, 'user' => $user] = signIn('ravi@example.com', 'ravi_k');

    // The whole body, not a path: `{enabled}` and nothing else is the entire read surface, so
    // there is no shape in which a later field could smuggle the value out. There is nothing
    // readable here -- only whether it is armed.
    expect(tspRead($ravi))->toBe(['enabled' => false]);
    expect(tspPinRow($user->id))->toBe(['armed' => false, 'attempts' => 5, 'locked' => null]);

    tspArm($ravi, '123456')->assertNoContent();

    expect(tspRead($ravi))->toBe(['enabled' => true]);

    $armed = tspHash($user->id);

    // Stored one-way, and the digest is emphatically not the digits: a column that happened to
    // hold `123456` would satisfy every behavioural assertion in this file, so the storage
    // claim is pinned where it lives.
    expect($armed)->toBeString()->not->toBe('123456')
        ->and(password_verify('123456', (string) $armed))->toBeTrue();

    /*
     * The rule is exactly six ASCII digits, and it is a permanent refusal -- 422
     * `validation_failed` with `fields.pin`, the ordinary validation shape, not a bespoke code.
     */
    foreach ([
        'five digits' => '12345',
        'seven digits' => '1234567',
        'letters' => 'abcdef',
        'a space inside' => '12 456',
        'a sign' => '+12345',
        'a decimal' => '1.2345',
        'arabic-indic digits' => '١٢٣٤٥٦',
        'a trailing newline' => "12345\n",
        'a json number' => 123456,
        'null' => null,
        'empty' => '',
        'an array' => ['123456'],
    ] as $why => $bad) {
        tspArm($ravi, $bad)
            ->assertStatus(422)
            ->assertJsonPath('error.code', 'validation_failed')
            ->assertJsonPath('error.fields.pin', ['invalid'], "PIN {$why} must be refused");

        expect(tspHash($user->id))->toBe($armed, "PIN {$why} must not disturb the armed secret");
    }

    // A CHANGE is the same verb with no ceremony: no current-PIN prompt, because an unlocked
    // signed-in phone can disarm it outright whatever ceremony we add, so demanding the old
    // one would be theatre.
    tspArm($ravi, '654321')->assertNoContent();

    expect(tspHash($user->id))->not->toBe($armed)
        ->and(password_verify('654321', (string) tspHash($user->id)))->toBeTrue()
        ->and(tspRead($ravi))->toBe(['enabled' => true]);

    // Disarm clears the secret AND the bookkeeping, and says nothing about whether there was
    // anything to clear -- the second call is a 204 too.
    tspDisarm($ravi)->assertNoContent();
    expect(tspRead($ravi))->toBe(['enabled' => false])
        ->and(tspPinRow($user->id))->toBe(['armed' => false, 'attempts' => 5, 'locked' => null]);

    tspDisarm($ravi)->assertNoContent();
    expect(tspRead($ravi))->toBe(['enabled' => false]);
});

it('arms and disarms without moving the account row, ending a session, or reaching another account', function () {
    ['token' => $ravi, 'user' => $ravi_] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $asha_] = signIn('asha@example.com', 'asha');

    /*
     * `RefreshDatabase` wraps the test in ONE transaction and Postgres' `now()` is the
     * TRANSACTION timestamp, so every raw write in a test shares one instant -- which means a
     * bump written by `SET updated_at = now()` would be byte-identical to no bump at all and
     * the assertion below would pass vacuously. Backdating the rows first restores the
     * distinction real elapsed time would give, exactly as `agePriorState()` does for the
     * delta cursors.
     */
    DB::update("UPDATE users SET updated_at = now() - interval '1 hour'");

    $before = [
        'ravi' => (string) DB::scalar('SELECT updated_at FROM users WHERE id = ?', [$ravi_->id]),
        'asha' => (string) DB::scalar('SELECT updated_at FROM users WHERE id = ?', [$asha_->id]),
    ];
    $credentials = (int) DB::scalar('SELECT count(*) FROM personal_access_tokens');

    tspArm($ravi, '123456')->assertNoContent();
    tspArm($ravi, '654321')->assertNoContent();
    tspDisarm($ravi)->assertNoContent();

    // `users.updated_at` is the user delta's inclusion gate. If arming moved it, every
    // correspondent's next delta would carry Ravi's row and a client could infer "something
    // private changed on that account" from the traffic alone. Three writes, none observable.
    expect((string) DB::scalar('SELECT updated_at FROM users WHERE id = ?', [$ravi_->id]))->toBe($before['ravi']);

    // Nothing was minted and nothing was revoked: a PIN is a door for NEW devices, never a
    // reason to sign the existing ones out.
    expect((int) DB::scalar('SELECT count(*) FROM personal_access_tokens'))->toBe($credentials)
        ->and((int) DB::scalar('SELECT count(*) FROM personal_access_tokens WHERE expires_at IS NOT NULL'))->toBe(0);

    // ...and the credential that did the arming still works, which is the only way to prove
    // the session survived rather than merely that a row did.
    expect(tspRead($ravi))->toBe(['enabled' => false]);

    // Every verb is a `/me` route, so "only your own account" is structural rather than
    // checked -- there is no route on which Asha's PIN could be named. Asha is untouched in
    // every column that could carry a leak.
    expect(tspRead($asha))->toBe(['enabled' => false])
        ->and(tspPinRow($asha_->id))->toBe(['armed' => false, 'attempts' => 5, 'locked' => null])
        ->and((string) DB::scalar('SELECT updated_at FROM users WHERE id = ?', [$asha_->id]))->toBe($before['asha']);
});

it('exposes exactly three PIN operations, all behind a credential and none of them a recovery', function () {
    $verbs = collect(Route::getRoutes()->getRoutes())
        ->filter(fn ($route) => str_starts_with($route->uri(), 'api/v1/me/pin'))
        ->flatMap(fn ($route) => array_diff($route->methods(), ['HEAD']))
        ->sort()
        ->values()
        ->all();

    // Read, set, clear. There IS NO FOURTH: a reset or recovery reachable through the email
    // channel would reduce the second factor to the first, and this is the assertion that
    // notices one being added.
    expect($verbs)->toBe(['DELETE', 'GET', 'PUT']);

    // And all three are authenticated acts. An unauthenticated caller cannot even read whether
    // an account has one -- the flag would be an enumeration oracle of exactly the kind the
    // sign-in ordering below exists to prevent.
    foreach ([['getJson', []], ['putJson', ['pin' => '123456']], ['deleteJson', []]] as [$method, $body]) {
        test()->{$method}('/api/v1/me/pin', $body)
            ->assertStatus(401)
            ->assertJsonPath('error.code', 'unauthenticated');
    }
});

it('demands the PIN at an armed account\'s email door and leaves the code alive for the retry', function () {
    ['token' => $ravi, 'user' => $user] = signIn('ravi@example.com', 'ravi_k');
    tspArm($ravi, '123456')->assertNoContent();

    $code = issueCode('ravi@example.com');
    $devices = (int) DB::scalar('SELECT count(*) FROM devices');

    $refused = tspVerify('ravi@example.com', $code, device: ['name' => 'Pixel 9', 'platform' => 'android']);

    // 409, not 401: the code was right and was deliberately not spent. A client branches on
    // this to show a PIN field rather than "wrong code".
    $refused->assertStatus(409)
        ->assertJsonPath('error.code', 'pin_required')
        ->assertJsonMissingPath('token')
        ->assertJsonMissingPath('device')
        ->assertJsonMissingPath('user');

    // THE CODE SURVIVES, unconsumed and uncharged, and no device or credential was minted on
    // the way to the refusal. The unconsumed code is the pending state; there is no
    // half-authenticated token for an attacker to steal and no window to expire other than the
    // code's own.
    expect(tspCodeRow('ravi@example.com'))->toBe(['consumed' => false, 'alive' => true, 'attempts' => 5])
        ->and((int) DB::scalar('SELECT count(*) FROM devices'))->toBe($devices)
        ->and(tspPinRow($user->id)['attempts'])->toBe(5);

    // An EMPTY pin is a missing pin, not a wrong one: 409 again, and no attempt spent. A
    // client that posts its blank field must not burn the budget.
    tspVerify('ravi@example.com', $code, '', ['name' => 'Pixel 9', 'platform' => 'android'])
        ->assertStatus(409)
        ->assertJsonPath('error.code', 'pin_required');

    expect(tspPinRow($user->id)['attempts'])->toBe(5)
        ->and(tspCodeRow('ravi@example.com')['consumed'])->toBeFalse();

    // THE SAME code, now carrying the PIN, completes sign-in exactly as an unarmed account's
    // verification does -- same 200, same body, a real credential and a real new device.
    $ok = tspVerify('ravi@example.com', $code, '123456', ['name' => 'Pixel 9', 'platform' => 'android']);

    $ok->assertOk()
        ->assertJsonPath('user.username', 'ravi_k')
        ->assertJsonPath('device.name', 'Pixel 9')
        ->assertJsonMissingPath('needs_profile');

    expect($ok->json('token'))->toBeString()->not->toBe('')
        ->and(tspCodeRow('ravi@example.com'))->toBe(['consumed' => true, 'alive' => false, 'attempts' => 5])
        ->and((int) DB::scalar('SELECT count(*) FROM devices'))->toBe($devices + 1);

    // And the credential the PIN gated is an ordinary one, with no lingering second-factor
    // state attached to it.
    expect(tspRead((string) $ok->json('token')))->toBe(['enabled' => true]);
});

it('answers a wrong code as a wrong code, byte for byte, whether or not the account has a PIN', function () {
    ['token' => $ravi, 'user' => $user] = signIn('ravi@example.com', 'ravi_k');
    tspArm($ravi, '123456')->assertNoContent();

    // The control: an account that never armed one.
    signIn('asha@example.com', 'asha');

    $armedCode = issueCode('ravi@example.com');
    $plainCode = issueCode('asha@example.com');

    $noPin = tspVerify('ravi@example.com', tspWrongCode($armedCode));
    $withPin = tspVerify('ravi@example.com', tspWrongCode($armedCode), '123456');
    $unarmed = tspVerify('asha@example.com', tspWrongCode($plainCode));
    $stranger = tspVerify('nobody@example.com', '123456');

    foreach (['no pin' => $noPin, 'correct pin' => $withPin, 'unarmed' => $unarmed, 'stranger' => $stranger] as $which => $response) {
        $response->assertStatus(401)->assertJsonPath('error.code', 'invalid_code', $which);
    }

    /*
     * BYTE FOR BYTE, not field by field. A decoded comparison would pass a body that had grown
     * a `pin_required: true` hint, a differing message, or a `retry_after` the armed branch
     * computed and the unarmed one did not -- and any of those is the oracle this ordering
     * exists to deny. Four distinguishable states (armed account, armed account with the right
     * PIN, unarmed account, address with no account at all) produce ONE refusal.
     */
    expect($noPin->getContent())->toBe($unarmed->getContent())
        ->and($withPin->getContent())->toBe($unarmed->getContent())
        ->and($stranger->getContent())->toBe($unarmed->getContent());

    // The gate was never reached, so the PIN budget is whole: a wrong code is not a way to
    // drain someone else's attempts into a lockout.
    expect(tspPinRow($user->id))->toBe(['armed' => true, 'attempts' => 5, 'locked' => null]);

    // The CODE budget is charged exactly as it would be on an unarmed account -- twice for
    // Ravi's two wrong codes, once for Asha's -- so the two budgets are visibly separate
    // rather than one counter wearing two names. The stranger's address is not even created:
    // an unsolicited address cannot be driven toward lockout by a caller who never requested a
    // code for it.
    expect(tspCodeRow('ravi@example.com')['attempts'])->toBe(3)
        ->and(tspCodeRow('asha@example.com')['attempts'])->toBe(4)
        ->and((int) DB::scalar('SELECT count(*) FROM auth_codes WHERE email = ?', ['nobody@example.com']))->toBe(0);

    tspVerify('ravi@example.com', $armedCode, '123456')->assertOk();
});

it('budgets wrong PINs, locks the gate when the budget runs out, and returns a whole one afterwards', function () {
    ['token' => $ravi, 'user' => $user] = signIn('ravi@example.com', 'ravi_k');
    tspArm($ravi, '123456')->assertNoContent();

    $budget = (int) config('skein.auth.max_attempts');
    $lockout = (int) config('skein.auth.lockout');

    // ONE wrong PIN: refused as `pin_invalid` (401, distinct from the 409 that means "you did
    // not send one"), one attempt spent -- and the code survives, which is proved by spending
    // it a line later rather than by reading a column.
    $code = issueCode('ravi@example.com');

    tspVerify('ravi@example.com', $code, '000000')
        ->assertStatus(401)
        ->assertJsonPath('error.code', 'pin_invalid');

    expect(tspPinRow($user->id))->toBe(['armed' => true, 'attempts' => $budget - 1, 'locked' => null])
        ->and(tspCodeRow('ravi@example.com'))->toBe(['consumed' => false, 'alive' => true, 'attempts' => 5]);

    tspVerify('ravi@example.com', $code, '123456', ['name' => 'Pixel 9', 'platform' => 'android'])->assertOk();

    // A correct PIN hands the WHOLE budget back, so attempts never leak across successful
    // sign-ins -- four bad guesses last week must not leave a user one mistake from a lockout
    // today.
    expect(tspPinRow($user->id))->toBe(['armed' => true, 'attempts' => $budget, 'locked' => null]);

    /*
     * Now spend the budget on a fresh code. The remaining count after each failure is the
     * interesting sequence: 4, 3, 2, 1, and then five -- because the exhausting failure arms
     * the lockout and restores the budget in one statement.
     */
    $code = issueCode('ravi@example.com');

    foreach ([4, 3, 2, 1, $budget] as $attempt => $remaining) {
        tspVerify('ravi@example.com', $code, '000000')
            ->assertStatus(401)
            ->assertJsonPath('error.code', 'pin_invalid', 'wrong PIN #'.($attempt + 1));

        expect(tspPinRow($user->id)['attempts'])->toBe($remaining, 'budget after wrong PIN #'.($attempt + 1));
    }

    expect(tspPinRow($user->id)['locked'])->not->toBeNull();

    // Even the CORRECT PIN is refused while the interval runs, and the refusal is the code
    // lockout's own -- same 423, same `account_locked`, same retry hint and header. Two gates,
    // one lockout vocabulary, so a client renders one "try again in fifteen minutes" screen
    // for both.
    $locked = tspVerify('ravi@example.com', $code, '123456');

    $locked->assertStatus(423)
        ->assertJsonPath('error.code', 'account_locked')
        ->assertHeader('Retry-After');

    expect($locked->json('error.retry_after'))->toBe($lockout)
        ->and((string) $locked->json('error.retry_after'))->toBe($locked->headers->get('Retry-After'));

    // The code is STILL alive and STILL uncharged after six PIN refusals. A lockout that also
    // spent the code would force a second email after the wait for no security gain, and a PIN
    // failure that charged the CODE budget would be the cross-budget drain property 2 forbids.
    expect(tspCodeRow('ravi@example.com'))->toBe(['consumed' => false, 'alive' => true, 'attempts' => 5]);

    // The interval passing is a backdated column, for `presenceAgeDevices()`'s reason: the
    // alternative is a fifteen-minute test.
    DB::update("UPDATE users SET pin_locked_until = now() - interval '1 second' WHERE id = ?", [$user->id]);

    tspVerify('ravi@example.com', $code, '123456', ['name' => 'Pixel 10', 'platform' => 'android'])
        ->assertOk()
        ->assertJsonPath('user.username', 'ravi_k');

    // A whole budget, no lockout, still armed: the account is exactly where it started, and
    // the code it was holding is finally spent.
    expect(tspPinRow($user->id))->toBe(['armed' => true, 'attempts' => $budget, 'locked' => null])
        ->and(tspCodeRow('ravi@example.com')['consumed'])->toBeTrue();
});

it('lets a signed-in device link a browser with no PIN, while the email door still demands one', function () {
    ['token' => $ravi, 'user' => $user] = signIn('ravi@example.com', 'ravi_k');
    tspArm($ravi, '123456')->assertNoContent();

    /*
     * The authenticated linking flow, end to end, with NO PIN anywhere in it -- and there is
     * no field on any of these three routes that would carry one. The confirmation is made BY
     * A SIGNED-IN DEVICE, which is a strictly stronger factor than the email code the PIN was
     * added to reinforce, so demanding the second factor here would protect nothing and would
     * strand anyone who armed a PIN from a browser they were already using.
     */
    $session = pairingOpen('Chrome on Windows')->assertOk()->json();

    pairingConfirm($ravi, $session['code'])->assertNoContent();

    $web = pairingCollect($session['secret'])->assertOk()->json();

    expect($web['token'])->toBeString()->not->toBe('')
        ->and($web['device']['platform'])->toBe('web')
        ->and((int) $web['user']['id'])->toBe((int) $user->id);

    // The minted credential is a working one, not a stub the PIN gate blunted downstream: the
    // PIN plays no role in any request other than the sign-in gate, so an ordinary
    // authenticated read answers on it immediately.
    expect(tspRead((string) $web['token']))->toBe(['enabled' => true]);

    // The bypass is scoped to the flow, not to the account: nothing about linking cleared,
    // disarmed or spent the PIN...
    expect(tspPinRow($user->id))->toBe(['armed' => true, 'attempts' => 5, 'locked' => null]);

    // ...and a fresh email-code sign-in on yet another device is unmoved by any of it.
    tspVerify('ravi@example.com', issueCode('ravi@example.com'), null, ['name' => 'Pixel 9', 'platform' => 'android'])
        ->assertStatus(409)
        ->assertJsonPath('error.code', 'pin_required');
});

it('leaves an account with no armed PIN exactly where it was, before and after one', function () {
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    expect(tspRead($asha))->toBe(['enabled' => false]);

    tspVerify('asha@example.com', issueCode('asha@example.com'), null, ['name' => 'Pixel 9', 'platform' => 'android'])
        ->assertOk()
        ->assertJsonPath('user.username', 'asha');

    // A STRAY pin on an unarmed account is ignored rather than refused. It has to be: a client
    // that armed a PIN, disarmed it from another device and still remembers the digits would
    // otherwise lock itself out of an account with no second factor on it.
    tspVerify('asha@example.com', issueCode('asha@example.com'), '999999', ['name' => 'Pixel 10', 'platform' => 'android'])
        ->assertOk()
        ->assertJsonPath('user.username', 'asha');

    expect(tspPinRow($ashaUser->id))->toBe(['armed' => false, 'attempts' => 5, 'locked' => null]);

    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    tspArm($ravi, '123456')->assertNoContent();

    $code = issueCode('ravi@example.com');

    tspVerify('ravi@example.com', $code, null, ['name' => 'Pixel 9', 'platform' => 'android'])
        ->assertStatus(409)
        ->assertJsonPath('error.code', 'pin_required');

    tspDisarm($ravi)->assertNoContent();

    tspVerify('ravi@example.com', $code, null, ['name' => 'Pixel 9', 'platform' => 'android'])
        ->assertOk()
        ->assertJsonPath('user.username', 'ravi_k');

    expect(tspPinRow($raviUser->id))->toBe(['armed' => false, 'attempts' => 5, 'locked' => null]);
});
