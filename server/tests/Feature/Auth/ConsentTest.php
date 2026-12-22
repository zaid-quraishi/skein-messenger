<?php

declare(strict_types=1);

use App\Models\User;
use App\Support\Normalise;
use Illuminate\Support\Facades\DB;

/* Consent -- POST /me/consent, and the `consent_owed` flag that summons it */

it('records nothing for a new account that verifies without policy_accepted, and names the owed version only on the delta', function (): void {
    $email = 'asha@example.com';
    $code = issueCode($email);

    $verify = $this->postJson('/api/v1/auth/verify', [
        'email' => $email,
        'code' => $code,
        'device' => ['name' => 'Pixel 8', 'platform' => 'android'],
    ])->assertOk();

    expect($verify->json('needs_profile'))->toBeTrue();
    expect($verify->json('consent_owed'))->toBeNull();

    $token = (string) $verify->json('token');
    $this->withToken($token)
        ->postJson('/api/v1/auth/profile', ['username' => 'asha_p', 'display_name' => 'Asha Patel'])
        ->assertOk()
        ->assertJsonMissingPath('consent_owed');

    $user = User::query()->where('email', Normalise::email($email))->firstOrFail();
    expect($user->consented_at)->toBeNull();
    expect($user->consent_version)->toBeNull();

    $this->withToken($token)->getJson('/api/v1/conversations')
        ->assertOk()
        ->assertJsonMissingPath('consent_owed')
        ->assertJsonPath('policy_version', (int) config('skein.consent_version'));
});

it('records consent and stops asking', function (): void {
    ['token' => $token, 'user' => $user] = signIn();

    expect($user->owesConsent())->toBeTrue();

    $this->withToken($token)->postJson('/api/v1/me/consent', ['version' => (int) config('skein.consent_version')])
        ->assertOk()
        ->assertJsonPath('consent_version', (int) config('skein.consent_version'));

    $user->refresh();
    expect($user->consented_at)->not->toBeNull();
    expect($user->consent_version)->toBe((int) config('skein.consent_version'));
    expect($user->owesConsent())->toBeFalse();
});

it('stores the POSTED version, not the configured one', function (): void {
    ['token' => $token, 'user' => $user] = signIn();

    // Configured AHEAD of what is posted, so storing the config value and storing the posted
    // value are DISTINGUISHABLE outcomes -- a client ahead of what this deployment currently
    // serves is exactly as real a case as one behind it (a canary APK, or a server briefly
    // rolled back).
    config()->set('skein.consent_version', 3);

    $this->withToken($token)->postJson('/api/v1/me/consent', ['version' => 5])
        ->assertOk()
        ->assertJsonPath('consent_version', 5);

    $user->refresh();
    expect($user->consent_version)->toBe(5)
        ->and($user->consented_at)->not->toBeNull();
});

it('does not discharge the obligation when the posted version is behind the configured one', function (): void {
    ['token' => $token, 'user' => $user] = signIn();

    config()->set('skein.consent_version', 2);

    // A stale APK, still rendering v1's words, posts what it actually showed.
    $this->withToken($token)->postJson('/api/v1/me/consent', ['version' => 1])
        ->assertOk()
        ->assertJsonPath('consent_version', null)
        ->assertJsonPath('consented_at', null);

    $user->refresh();
    expect($user->consent_version)->toBeNull()
        ->and($user->consented_at)->toBeNull()
        ->and($user->owesConsent())->toBeTrue();
});

it('treats a missing version as 1, the version every APK shipped before this field existed', function (): void {
    ['token' => $token, 'user' => $user] = signIn();

    config()->set('skein.consent_version', 1);

    $this->withToken($token)->postJson('/api/v1/me/consent')
        ->assertOk()
        ->assertJsonPath('consent_version', 1);

    expect($user->refresh()->consent_version)->toBe(1);
});

it('reaches an already-signed-in device through GET /conversations, since tokens never expire', function (): void {
    ['token' => $token, 'user' => $user] = signIn();

    expect($user->owesConsent())->toBeTrue();

    // Tokens never expire, so verify/profile reach this account only once, at sign-in.
    $this->withToken($token)->getJson('/api/v1/conversations')
        ->assertOk()
        ->assertJsonMissingPath('consent_owed')
        ->assertJsonPath('policy_version', (int) config('skein.consent_version'));

    $this->withToken($token)->postJson('/api/v1/me/consent', ['version' => (int) config('skein.consent_version')])->assertOk();

    // Discharged: the version stops riding the same poll the moment it is given.
    $this->withToken($token)->getJson('/api/v1/conversations')
        ->assertOk()
        ->assertJsonMissingPath('policy_version');
});

it('reaches a signed-in device through GET /conversations after a config bump too', function (): void {
    ['token' => $token, 'user' => $user] = signIn();
    $this->withToken($token)->postJson('/api/v1/me/consent', ['version' => (int) config('skein.consent_version')])->assertOk();

    $this->withToken($token)->getJson('/api/v1/conversations')
        ->assertOk()
        ->assertJsonMissingPath('policy_version');

    config()->set('skein.consent_version', (int) config('skein.consent_version') + 1);

    expect($user->refresh()->owesConsent())->toBeTrue();

    $this->withToken($token)->getJson('/api/v1/conversations')
        ->assertOk()
        ->assertJsonMissingPath('consent_owed')
        ->assertJsonPath('policy_version', (int) config('skein.consent_version'));
});

it('is silent about consent on a later sign-in once it has been given', function (): void {
    ['token' => $token] = signIn();
    $this->withToken($token)->postJson('/api/v1/me/consent', ['version' => (int) config('skein.consent_version')])->assertOk();

    $code = issueCode('ravi@example.com');

    $this->postJson('/api/v1/auth/verify', [
        'email' => 'ravi@example.com',
        'code' => $code,
        'device' => ['name' => 'Pixel 8', 'platform' => 'android'],
    ])->assertOk()->assertJsonMissingPath('consent_owed');
});

/*
 * The property the client's retry depends on. `ConsentController`'s docblock has the argument:
 * a `409` on a retried write would present to a user as a refusal of consent they had already
 * given, on the last screen of onboarding, with no way forward. So a second call succeeds AND
 * leaves the first timestamp alone -- the record is of when they agreed, not of when the
 * network last recovered.
 */
it('is idempotent, and a retry does not rewrite when the agreement happened', function (): void {
    ['token' => $token, 'user' => $user] = signIn();

    $configured = (int) config('skein.consent_version');
    $this->withToken($token)->postJson('/api/v1/me/consent', ['version' => $configured])->assertOk();
    $user->refresh();
    $first = $user->consented_at;

    $this->travel(5)->minutes();

    $this->withToken($token)->postJson('/api/v1/me/consent', ['version' => $configured])->assertOk();
    $user->refresh();

    expect($user->consented_at->equalTo($first))->toBeTrue();
});

it('re-asks everybody exactly once when the configured version rises', function (): void {
    ['token' => $token, 'user' => $user] = signIn();
    // Cleared first, at the version actually configured.
    $this->withToken($token)
        ->postJson('/api/v1/me/consent', ['version' => (int) config('skein.consent_version')])
        ->assertOk();
    expect($user->refresh()->owesConsent())->toBeFalse();

    config()->set('skein.consent_version', (int) config('skein.consent_version') + 1);

    expect($user->refresh()->owesConsent())->toBeTrue();

    $this->withToken($token)->getJson('/api/v1/conversations')
        ->assertOk()
        ->assertJsonPath('policy_version', (int) config('skein.consent_version'));

    $code = issueCode('ravi@example.com');
    $this->postJson('/api/v1/auth/verify', [
        'email' => 'ravi@example.com',
        'code' => $code,
        'device' => ['name' => 'Pixel 8', 'platform' => 'android'],
    ])->assertOk()->assertJsonMissingPath('consent_owed');

    $this->withToken($token)
        ->postJson('/api/v1/me/consent', ['version' => (int) config('skein.consent_version')])
        ->assertOk();
    expect($user->refresh()->owesConsent())->toBeFalse();
});

/*
 * A server rolled back below a version a row already carries. The row's owner agreed to words
 * strictly NEWER than the ones now on offer; asking again would be asking them to downgrade
 * their own agreement, and writing the lower number would destroy the evidence of the higher
 * one. `User::owesConsent` uses `<` rather than `!==` for exactly this, and this is the case
 * that tells the difference.
 */
it('does not lower a row that is ahead of a rolled-back deployment', function (): void {
    ['token' => $token, 'user' => $user] = signIn();

    $ahead = (int) config('skein.consent_version') + 3;
    $user->forceFill(['consented_at' => now(), 'consent_version' => $ahead])->save();

    expect($user->refresh()->owesConsent())->toBeFalse();

    $this->withToken($token)->postJson('/api/v1/me/consent')->assertOk();

    expect($user->refresh()->consent_version)->toBe($ahead);
});

/*
 * The stamp goes out on the same grid as every other timestamp this API serves --
 * `Present::stamp`, which is `toIso8601ZuluString('millisecond')`. The migration argues at
 * length that the column is `timestamptz(3)` for exactly that reason, and the first draft of
 * the controller then serialised it with `toJSON()`, putting microseconds and a numeric offset
 * on the one value in the system whose job is to be evidence. Pinned here so it cannot drift
 * back.
 */
it('serves the timestamp on the wire format every other stamp uses', function (): void {
    ['token' => $token] = signIn();

    $at = $this->withToken($token)->postJson('/api/v1/me/consent', ['version' => (int) config('skein.consent_version')])
        ->assertOk()
        ->json('consented_at');

    expect($at)->toMatch('/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$/');
});

it('refuses an unauthenticated caller', function (): void {
    $this->postJson('/api/v1/me/consent')->assertUnauthorized();
});

/*
 * There is no route on which another account's consent can be named, which is why
 * `/me/consent` is a `/me/` route at all -- `PresenceController`'s argument, applied here.
 * This asserts the structural property rather than a check: two accounts, one token, and only
 * the token's own row moves.
 */
it('records consent only against the calling account', function (): void {
    ['token' => $tokenA, 'user' => $a] = signIn('asha@example.com', 'asha_p');
    ['user' => $b] = signIn('bhav@example.com', 'bhav_s');

    $this->withToken($tokenA)->postJson('/api/v1/me/consent', ['version' => (int) config('skein.consent_version')])->assertOk();

    expect($a->refresh()->consented_at)->not->toBeNull();
    expect($b->refresh()->consented_at)->toBeNull();
});

/*
 * Silent acceptance at sign-in -- `policy_accepted` on `POST /auth/verify`
 *
 * The line under "Send code" replaces a blocking screen.
 */

it('records consent on verify for a brand-new account, and profile carries no consent_owed', function (): void {
    $email = 'asha@example.com';
    $code = issueCode($email);

    $verify = $this->postJson('/api/v1/auth/verify', [
        'email' => $email,
        'code' => $code,
        'device' => ['name' => 'Pixel 8', 'platform' => 'android'],
        'policy_accepted' => true,
    ])->assertOk();

    expect($verify->json('needs_profile'))->toBeTrue();
    expect($verify->json('consent_owed'))->toBeNull();

    $user = User::query()->where('email', Normalise::email($email))->firstOrFail();
    $configured = (int) config('skein.consent_version');

    expect($user->consent_version)->toBe($configured);
    expect($user->consented_at)->not->toBeNull();
    expect($user->consented_at->diffInSeconds(now()))->toBeLessThanOrEqual(1);
    expect($user->owesConsent())->toBeFalse();

    // The step that actually reaches the chat list for a new account: it must not carry
    // `consent_owed`, because verify already recorded it.
    $this->withToken((string) $verify->json('token'))
        ->postJson('/api/v1/auth/profile', ['username' => 'asha_p', 'display_name' => 'Asha Patel'])
        ->assertOk()
        ->assertJsonMissingPath('consent_owed');
});

it('records consent on verify for a returning account at an old version, and the response carries no consent_owed', function (): void {
    ['user' => $user] = signIn();
    $user->forceFill(['consented_at' => now()->subDay(), 'consent_version' => 1])->save();

    config()->set('skein.consent_version', 2);
    expect($user->refresh()->owesConsent())->toBeTrue();

    $code = issueCode('ravi@example.com');
    $verify = $this->postJson('/api/v1/auth/verify', [
        'email' => 'ravi@example.com',
        'code' => $code,
        'device' => ['name' => 'Pixel 7', 'platform' => 'android'],
        'policy_accepted' => true,
    ])->assertOk();

    expect($verify->json('consent_owed'))->toBeNull();

    $user->refresh();
    expect($user->consent_version)->toBe(2);
    expect($user->owesConsent())->toBeFalse();
});

it('writes nothing on a verify without policy_accepted, and tells an older build nothing it could loop on', function (): void {
    ['user' => $user] = signIn();
    expect($user->owesConsent())->toBeTrue();

    $code = issueCode('ravi@example.com');
    $this->postJson('/api/v1/auth/verify', [
        'email' => 'ravi@example.com',
        'code' => $code,
        'device' => ['name' => 'Pixel 7', 'platform' => 'android'],
    ])->assertOk()->assertJsonMissingPath('consent_owed');

    expect($user->refresh()->consented_at)->toBeNull();
    expect($user->owesConsent())->toBeTrue();
});

it('writes nothing on a PIN-refused verify even with policy_accepted, and the PIN resubmission records it', function (): void {
    ['token' => $token, 'user' => $user] = signIn();
    $this->withToken($token)->putJson('/api/v1/me/pin', ['pin' => '123456'])->assertNoContent();

    $code = issueCode('ravi@example.com');

    $this->postJson('/api/v1/auth/verify', [
        'email' => 'ravi@example.com',
        'code' => $code,
        'device' => ['name' => 'Pixel 9', 'platform' => 'android'],
        'policy_accepted' => true,
    ])->assertStatus(409)->assertJsonPath('error.code', 'pin_required');

    expect($user->refresh()->consented_at)->toBeNull();
    expect($user->owesConsent())->toBeTrue();

    $this->postJson('/api/v1/auth/verify', [
        'email' => 'ravi@example.com',
        'code' => $code,
        'pin' => '123456',
        'device' => ['name' => 'Pixel 9', 'platform' => 'android'],
        'policy_accepted' => true,
    ])->assertOk();

    expect($user->refresh()->owesConsent())->toBeFalse();
    expect($user->consented_at)->not->toBeNull();
});

it('keeps the first timestamp when an already-consented account verifies again with policy_accepted', function (): void {
    ['token' => $token, 'user' => $user] = signIn();
    $this->withToken($token)->postJson('/api/v1/me/consent', ['version' => (int) config('skein.consent_version')])->assertOk();
    $user->refresh();
    $first = $user->consented_at;

    $this->travel(5)->minutes();

    $code = issueCode('ravi@example.com');
    $this->postJson('/api/v1/auth/verify', [
        'email' => 'ravi@example.com',
        'code' => $code,
        'device' => ['name' => 'Pixel X', 'platform' => 'android'],
        'policy_accepted' => true,
    ])->assertOk()->assertJsonMissingPath('consent_owed');

    expect($user->refresh()->consented_at->equalTo($first))->toBeTrue();
});

it('refuses a non-boolean policy_accepted with 422 naming the field', function (): void {
    $email = 'asha@example.com';
    $code = issueCode($email);

    $this->postJson('/api/v1/auth/verify', [
        'email' => $email,
        'code' => $code,
        'device' => ['name' => 'Pixel 8', 'platform' => 'android'],
        'policy_accepted' => 'nope',
    ])->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonStructure(['error' => ['fields' => ['policy_accepted']]]);
});

/*
 * The non-blocking notice -- `policy_version` on the conversation delta, and never
 * `consent_owed`
 */

it('carries policy_version on the conversation delta while owed, never consent_owed, and neither once recorded', function (): void {
    ['token' => $token] = signIn();
    $configured = (int) config('skein.consent_version');

    $this->withToken($token)->getJson('/api/v1/conversations')
        ->assertOk()
        ->assertJsonMissingPath('consent_owed')
        ->assertJsonPath('policy_version', $configured);

    $this->withToken($token)->postJson('/api/v1/me/consent', ['version' => $configured])->assertOk();

    $this->withToken($token)->getJson('/api/v1/conversations')
        ->assertOk()
        ->assertJsonMissingPath('consent_owed')
        ->assertJsonMissingPath('policy_version');
});

it('carries the CURRENT policy_version on the conversation delta after a config bump', function (): void {
    ['token' => $token, 'user' => $user] = signIn();
    $this->withToken($token)
        ->postJson('/api/v1/me/consent', ['version' => (int) config('skein.consent_version')])
        ->assertOk();
    $this->withToken($token)->getJson('/api/v1/conversations')
        ->assertOk()
        ->assertJsonMissingPath('consent_owed')
        ->assertJsonMissingPath('policy_version');

    config()->set('skein.consent_version', (int) config('skein.consent_version') + 1);
    expect($user->refresh()->owesConsent())->toBeTrue();

    $this->withToken($token)->getJson('/api/v1/conversations')
        ->assertOk()
        ->assertJsonMissingPath('consent_owed')
        ->assertJsonPath('policy_version', (int) config('skein.consent_version'));
});

/*
 * The consent log -- one append-only row per agreement
 *
 * `users.consented_at` / `consent_version` hold the CURRENT state, which is all `owesConsent()`
 * needs. They cannot hold history: the 1 -> 2 bump overwrites every v1 record, and those were
 * given by an explicit tap. Nor can they say how agreement was given. A controller has to be
 * able to show both, so every write `recordConsent` performs also appends one `consent_events`
 * row, in the same transaction.
 */

function consentEvents(User $user): array
{
    return DB::table('consent_events')
        ->where('user_id', $user->id)
        ->orderBy('id')
        ->get(['version', 'source', 'device_id'])
        ->map(fn (object $row): array => (array) $row)
        ->all();
}

it('logs a sign-in agreement with its source and the device that signed in', function (): void {
    $email = 'asha@example.com';
    $code = issueCode($email);

    $verify = $this->postJson('/api/v1/auth/verify', [
        'email' => $email,
        'code' => $code,
        'device' => ['name' => 'Pixel 8', 'platform' => 'android'],
        'policy_accepted' => true,
    ])->assertOk();

    $user = User::query()->where('email', Normalise::email($email))->firstOrFail();

    expect(consentEvents($user))->toBe([[
        'version' => (int) config('skein.consent_version'),
        'source' => 'sign_in',
        'device_id' => (int) $verify->json('device.id'),
    ]]);
});

it('logs a notice agreement with its source and the calling device', function (): void {
    ['token' => $token, 'user' => $user, 'device_id' => $deviceId] = signIn();

    $this->withToken($token)
        ->postJson('/api/v1/me/consent', ['version' => (int) config('skein.consent_version')])
        ->assertOk();

    expect(consentEvents($user))->toBe([[
        'version' => (int) config('skein.consent_version'),
        'source' => 'notice',
        'device_id' => $deviceId,
    ]]);
});

it('keeps the earlier agreement when a version bump is agreed to, so the upgrade leaves both events', function (): void {
    config()->set('skein.consent_version', 1);
    ['token' => $token, 'user' => $user, 'device_id' => $deviceId] = signIn();
    $this->withToken($token)->postJson('/api/v1/me/consent', ['version' => 1])->assertOk();

    config()->set('skein.consent_version', 2);
    $code = issueCode('ravi@example.com');
    $verify = $this->postJson('/api/v1/auth/verify', [
        'email' => 'ravi@example.com',
        'code' => $code,
        'device' => ['name' => 'Pixel 7', 'platform' => 'android'],
        'policy_accepted' => true,
    ])->assertOk();

    expect(consentEvents($user))->toBe([
        ['version' => 1, 'source' => 'notice', 'device_id' => $deviceId],
        ['version' => 2, 'source' => 'sign_in', 'device_id' => (int) $verify->json('device.id')],
    ]);
    expect($user->refresh()->consent_version)->toBe(2);
});

it('logs nothing for a write that records nothing: a retry, or a version behind the configured one', function (): void {
    ['token' => $token, 'user' => $user] = signIn();
    $configured = (int) config('skein.consent_version');

    $this->withToken($token)->postJson('/api/v1/me/consent', ['version' => $configured - 1])->assertOk();
    expect(consentEvents($user))->toBe([]);

    $this->withToken($token)->postJson('/api/v1/me/consent', ['version' => $configured])->assertOk();
    $this->withToken($token)->postJson('/api/v1/me/consent', ['version' => $configured])->assertOk();
    expect(consentEvents($user))->toHaveCount(1);
});

it('carries every agreement recorded before the log existed into it, as the original screen', function (): void {
    ['user' => $user] = signIn();
    $at = now()->subDays(3)->startOfSecond();
    $user->forceFill(['consented_at' => $at, 'consent_version' => 1])->save();
    ['user' => $never] = signIn('bhav@example.com', 'bhav_s');

    // Re-run the migration over rows that predate it: its backfill is the only thing that
    // keeps a v1 record once the v2 write overwrites the columns.
    $migration = require database_path('migrations/2026_09_22_100000_create_consent_events_table.php');
    $migration->down();
    $migration->up();

    expect(consentEvents($user))->toBe([['version' => 1, 'source' => 'legacy_screen', 'device_id' => null]]);
    expect(consentEvents($never))->toBe([]);
    expect(DB::table('consent_events')->where('user_id', $user->id)->value('recorded_at'))
        ->toStartWith($at->format('Y-m-d H:i:s'));
});
