<?php

declare(strict_types=1);

use App\Actions\Auth\IssueAuthCode;
use App\Models\User;
use App\Support\TestAccountsGuard;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;
use Illuminate\Testing\TestResponse;
use Tests\Support\Sweeps;

/*
 * SKEIN_AUTH_TEST_ACCOUNTS, the per-address allowlist
 *
 * An entry replaces where one LISTED address's code comes from and nothing else: the same
 * upsert, the same hash, the same attempt budget. Unset, or empty (compose's default), every
 * address draws a random code -- and CRITICALLY, an address NOT in the map always draws a
 * random code even while the map is configured for other addresses, which is the property that
 * distinguishes this from its predecessor (`SKEIN_AUTH_FIXED_CODE`, a global override with no
 * allowlist at all). Through the real routes, so the limiter and the CAS are in the path.
 */

function startFixed(string $email): TestResponse
{
    return test()->postJson('/api/v1/auth/start', ['email' => $email]);
}

function verifyFixed(string $email, string $code): TestResponse
{
    return test()->postJson('/api/v1/auth/verify', [
        'email' => $email,
        'code' => $code,
        'device' => ['name' => 'Pixel 8', 'platform' => 'android'],
    ]);
}

it('signs a LISTED address in with its configured code', function () {
    Queue::fake();
    config()->set('skein.auth.test_accounts', 'demo-1@example.test:000000,demo-2@example.test:111111');

    $log = Sweeps::logDuring(function () {
        startFixed('demo-1@example.test')->assertStatus(202);
        startFixed('demo-2@example.test')->assertStatus(202);

        // Stored exactly as a random code is: hashed and peppered, never in the clear.
        $stored = DB::select("SELECT email, encode(code_hash, 'hex') AS h FROM auth_codes ORDER BY email");
        expect($stored[0]->h)->toBe(IssueAuthCode::hash('000000'))
            ->and($stored[1]->h)->toBe(IssueAuthCode::hash('111111'));

        verifyFixed('demo-1@example.test', '000000')->assertOk()->assertJsonStructure(['token']);
        verifyFixed('demo-2@example.test', '111111')->assertOk()->assertJsonStructure(['token']);
    });

    expect(User::query()->orderBy('email')->pluck('email')->all())
        ->toBe(['demo-1@example.test', 'demo-2@example.test'])
        ->and(substr_count($log, 'auth.fixed_code_issued'))->toBe(2);
});

it('draws a RANDOM code for an unlisted address while a test account is configured', function () {
    // The property `SKEIN_AUTH_FIXED_CODE` never had: the map is an allowlist, so an address
    // not on it is unaffected by the map existing at all -- there is no way to sign in as an
    // address that is not listed.
    config()->set('skein.auth.test_accounts', 'demo-1@example.test:000000');

    $log = Sweeps::logDuring(function () {
        startFixed('bystander@example.test')->assertStatus(202);
    });

    $stored = DB::selectOne("SELECT encode(code_hash, 'hex') AS h FROM auth_codes WHERE email = ?", ['bystander@example.test']);
    expect($stored->h)->not->toBe(IssueAuthCode::hash('000000'))
        ->and($log)->not->toContain('auth.fixed_code_issued');

    verifyFixed('bystander@example.test', '000000')
        ->assertStatus(401)
        ->assertJsonPath('error.code', 'invalid_code');
});

it('still refuses a wrong code and spends an attempt when a fixed code is set', function () {
    Queue::fake();
    config()->set('skein.auth.test_accounts', 'demo-1@example.test:000000');

    startFixed('demo-1@example.test')->assertStatus(202);

    verifyFixed('demo-1@example.test', '123456')
        ->assertStatus(401)
        ->assertJsonPath('error.code', 'invalid_code');

    expect(DB::table('auth_codes')->where('email', 'demo-1@example.test')->value('attempts_left'))->toBe(4)
        ->and(User::query()->count())->toBe(0);

    // The budget is spent, not the code: the right one still works inside its TTL.
    verifyFixed('demo-1@example.test', '000000')->assertOk();
});

it('issues random codes, and logs nothing, when the map is unset or empty', function (?string $unset) {
    config()->set('skein.auth.test_accounts', $unset);

    $codes = [];
    $log = Sweeps::logDuring(function () use (&$codes) {
        foreach (range(1, 8) as $n) {
            $codes[] = issueCode("random-{$n}@example.test");
        }
    });

    // Eight identical draws from a million-wide CSPRNG is a 1-in-10^42 event.
    expect($codes)->each->toMatch('/\A[0-9]{6}\z/')
        ->and(count(array_unique($codes)))->toBeGreaterThan(1)
        ->and($log)->not->toContain('auth.fixed_code_issued');
})->with([
    'unset' => [null],
    'empty, which is what compose passes' => [''],
]);

it('throws on a listed code that is not exactly six digits, and stores nothing', function (string $bad) {
    config()->set('skein.auth.test_accounts', "demo-1@example.test:{$bad}");

    expect(fn () => app(IssueAuthCode::class)->handle('demo-1@example.test'))
        ->toThrow(LogicException::class, 'SKEIN_AUTH_TEST_ACCOUNTS code for demo-1@example.test must be exactly 6 digits.');

    expect(DB::table('auth_codes')->count())->toBe(0);
})->with([
    'five digits' => ['12345'],
    'seven digits' => ['1234567'],
    'letters' => ['abcdef'],
]);

it('drops a malformed entry rather than breaking every OTHER listed address', function () {
    config()->set('skein.auth.test_accounts', 'not-a-valid-entry,demo-1@example.test:000000');

    $code = app(IssueAuthCode::class)->handle('demo-1@example.test');

    expect($code)->not->toBeNull()
        ->and($code['code'])->toBe('000000');
});

it('refuses to boot with the map set under APP_ENV=production, unless the override is also set', function () {
    config()->set('skein.auth.test_accounts', 'reviewer@example.test:000000');
    config()->set('skein.auth.test_accounts_allow_production', false);
    app()->detectEnvironment(fn () => 'production');

    expect(fn () => TestAccountsGuard::assertSafeToBoot(app()))
        ->toThrow(RuntimeException::class, 'SKEIN_AUTH_TEST_ACCOUNTS is set under APP_ENV=production');
});

it('boots under APP_ENV=production when the explicit override is set', function () {
    config()->set('skein.auth.test_accounts', 'reviewer@example.test:000000');
    config()->set('skein.auth.test_accounts_allow_production', true);
    app()->detectEnvironment(fn () => 'production');

    TestAccountsGuard::assertSafeToBoot(app());

    expect(true)->toBeTrue();
});

it('signs ANY unlisted address in with the wildcard code', function () {
    Queue::fake();
    config()->set('skein.auth.test_accounts', '*:000000');

    $log = Sweeps::logDuring(function () {
        foreach (['first@example.test', 'second@example.test'] as $email) {
            startFixed($email)->assertStatus(202);
            verifyFixed($email, '000000')->assertOk()->assertJsonStructure(['token']);
        }
    });

    expect(User::query()->orderBy('email')->pluck('email')->all())
        ->toBe(['first@example.test', 'second@example.test'])
        ->and(substr_count($log, 'auth.fixed_code_issued'))->toBe(2);
});

it('lets an exact entry win over the wildcard', function () {
    Queue::fake();
    config()->set('skein.auth.test_accounts', '*:000000,reviewer@example.test:111111');

    startFixed('reviewer@example.test')->assertStatus(202);
    verifyFixed('reviewer@example.test', '000000')->assertStatus(401)->assertJsonPath('error.code', 'invalid_code');
    verifyFixed('reviewer@example.test', '111111')->assertOk();

    startFixed('anyone@example.test')->assertStatus(202);
    verifyFixed('anyone@example.test', '000000')->assertOk();
});

it('still refuses a wrong code and spends an attempt under the wildcard', function () {
    Queue::fake();
    config()->set('skein.auth.test_accounts', '*:000000');

    startFixed('anyone@example.test')->assertStatus(202);

    verifyFixed('anyone@example.test', '123456')
        ->assertStatus(401)
        ->assertJsonPath('error.code', 'invalid_code');

    expect(DB::table('auth_codes')->where('email', 'anyone@example.test')->value('attempts_left'))->toBe(4)
        ->and(User::query()->count())->toBe(0);
});

it('refuses to boot with the wildcard under APP_ENV=production, unless the override is also set', function () {
    config()->set('skein.auth.test_accounts', '*:000000');
    config()->set('skein.auth.test_accounts_allow_production', false);
    app()->detectEnvironment(fn () => 'production');

    expect(fn () => TestAccountsGuard::assertSafeToBoot(app()))
        ->toThrow(RuntimeException::class, 'SKEIN_AUTH_TEST_ACCOUNTS is set under APP_ENV=production');
});

it('boots under APP_ENV=production when no test accounts are configured', function () {
    config()->set('skein.auth.test_accounts', '');
    config()->set('skein.auth.test_accounts_allow_production', false);
    app()->detectEnvironment(fn () => 'production');

    TestAccountsGuard::assertSafeToBoot(app());

    expect(true)->toBeTrue();
});
