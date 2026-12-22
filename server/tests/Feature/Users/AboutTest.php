<?php

declare(strict_types=1);

use App\Models\User;
use App\Support\ErrorCode;
use Illuminate\Support\Facades\DB;
use Illuminate\Testing\TestResponse;

/*
 * PATCH /me/profile — the about text.
 *
 * `UpdateProfileTest` covers the display name and the propagation property that makes it free.
 */

/**
 * Named `patchMe` and not `patchProfile`: Pest loads every test file into one process, so
 * `UpdateProfileTest`'s helper of that name is already declared.
 */
function patchMe(string $token, array $body): TestResponse
{
    return test()->withToken($token)->patchJson('/api/v1/me/profile', $body);
}

function storedAbout(int $userId): ?string
{
    return User::query()->findOrFail($userId)->about;
}

it('sets and clears the about text, in the response and in the row', function () {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');

    // Trimmed on the way in, like the display name.
    patchMe($token, ['about' => '  Building small things carefully.  '])
        ->assertOk()
        ->assertJsonPath('user.about', 'Building small things carefully.');

    expect(storedAbout($user->id))->toBe('Building small things carefully.');

    // Absent is the ordinary state, so clearing returns the user to it rather than to a stored
    // default sentence.
    patchMe($token, ['about' => null])
        ->assertOk()
        ->assertJsonPath('user.about', null);

    expect(storedAbout($user->id))->toBeNull();
});

it('accepts exactly the configured bound, which is the column width', function () {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');

    $max = (int) config('skein.profile.about_max');
    $atBound = str_repeat('a', $max);

    // `about_max` is pinned to `users.about varchar(140)`. If the config were raised without
    // the column, this stores and Postgres raises a 22001 — so the value landing whole is the
    // assertion that the two still agree.
    patchMe($token, ['about' => $atBound])
        ->assertOk()
        ->assertJsonPath('user.about', $atBound);

    expect($max)->toBe(140)
        ->and(mb_strlen((string) storedAbout($user->id), 'UTF-8'))->toBe($max);
});

it('refuses a permanently invalid about text and leaves the stored value alone', function (string $value) {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');

    patchMe($token, ['about' => 'Kept.'])->assertOk();

    $response = patchMe($token, ['about' => $value])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');

    // Permanent, never retryable: the same characters cannot become acceptable later, so a
    // client outbox parks the change rather than retrying it for ever. `retryable()` is `429
    // || >= 500` and this is neither.
    expect(ErrorCode::from((string) $response->json('error.code'))->retryable())->toBeFalse()
        ->and(storedAbout($user->id))->toBe('Kept.');
})->with([
    // Whitespace-only is a typo; `null` is an intent. Only the second clears. These two reach
    // the action as "" only because `bootstrap/app.php` exempts this route from
    // ConvertEmptyStringsToNull — without that they arrive as null and CLEAR the field with a
    // 200, so this pair is the test that guards the exemption.
    'whitespace only' => '   ',
    'an empty string' => '',
    'one code point over the bound' => str_repeat('a', 141),
    // The display name's own forbidden set, shared rather than copied: an about line renders
    // directly beneath a name, so it is a place to draw a name.
    'a zero-width character' => "Building\u{200B}things",
    'a bidirectional override' => "Building\u{202E}things",
    // In the same set, which is why an about text is single-line by construction rather than
    // by a separate rule.
    'a line break' => "Building\nthings",
]);

it('changes both fields in one request, with one write and one updated_at bump', function () {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');

    // The write uses the DATABASE clock, which Carbon's travel() cannot move — so rewind the
    // row and assert the write pulled it forward.
    DB::update("UPDATE users SET updated_at = now() - interval '1 hour' WHERE id = :id", ['id' => $user->id]);
    $before = User::query()->findOrFail($user->id)->updated_at;

    $writes = 0;
    DB::listen(function ($query) use (&$writes) {
        if (str_starts_with(ltrim($query->sql), 'UPDATE users')) {
            $writes++;
        }
    });

    patchMe($token, ['display_name' => 'Asha R.', 'about' => 'Building small things carefully.'])
        ->assertOk()
        ->assertJsonPath('user.display_name', 'Asha R.')
        ->assertJsonPath('user.about', 'Building small things carefully.');

    $row = User::query()->findOrFail($user->id);

    expect($writes)->toBe(1)
        ->and($row->display_name)->toBe('Asha R.')
        ->and($row->about)->toBe('Building small things carefully.')
        ->and($row->updated_at->greaterThan($before))->toBeTrue();
});

it('leaves an omitted field unchanged and clears one sent as an explicit null', function () {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');

    patchMe($token, ['display_name' => 'Asha R.', 'about' => 'Building things.'])->assertOk();

    // `display_name` omitted.
    patchMe($token, ['about' => 'Now shipping things.'])
        ->assertOk()
        ->assertJsonPath('user.display_name', 'Asha R.')
        ->assertJsonPath('user.about', 'Now shipping things.');

    // `about` omitted — the field a partial update is most likely to lose.
    patchMe($token, ['display_name' => 'Asha K.'])
        ->assertOk()
        ->assertJsonPath('user.display_name', 'Asha K.')
        ->assertJsonPath('user.about', 'Now shipping things.');

    // Present and null: the one input that clears.
    patchMe($token, ['about' => null])
        ->assertOk()
        ->assertJsonPath('user.display_name', 'Asha K.')
        ->assertJsonPath('user.about', null);

    $row = User::query()->findOrFail($user->id);

    expect($row->display_name)->toBe('Asha K.')
        ->and($row->about)->toBeNull()
        // Never touched by any of the four, exactly as the display name path already
        // guarantees.
        ->and($row->username)->toBe('asha');
});

it('writes only the caller, whatever else the body names', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId] = pair();

    // There is no route on which another user's profile could be named — `/me` is what makes
    // "only your own" structural rather than checked. The ids below are the closest a caller
    // can get, and the action reads none of them: it writes `$request->user()`.
    patchMe($ravi, ['about' => 'Mine.', 'id' => $ashaId, 'user_id' => $ashaId])->assertOk();

    expect(storedAbout($raviId))->toBe('Mine.')
        ->and(storedAbout($ashaId))->toBeNull();
});

it('reaches a peer through the delta that already carried the user record', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $cursor = agePriorState();

    patchMe($asha, ['about' => 'Building small things carefully.'])->assertOk();

    // The conversation re-enters the page for an ordinary reason — a message — and condition
    // (3) then returns every referenced user whose `updated_at` moved past the cursor, which
    // the profile edit's own statement did. That is the entire propagation mechanism: no new
    // frame, no fan-out job, no cursor, and nothing in `FetchConversationDelta` was changed to
    // carry it.
    send($asha, $cid, 'hello')->assertCreated();

    $delivered = deliveredUser(delta($ravi, ['since' => $cursor]), $ashaId);

    expect($delivered)->not->toBeNull()
        ->and($delivered['about'])->toBe('Building small things carefully.');
});

it('delivers the same user keys from the profile edit and from the conversation delta', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId] = pair();

    $edited = patchMe($asha, ['about' => 'Building small things carefully.'])
        ->assertOk()
        ->json('user');

    $delivered = deliveredUser(delta($ravi), $ashaId);

    $editedKeys = array_keys($edited);
    $deliveredKeys = array_keys((array) $delivered);
    sort($editedKeys);
    sort($deliveredKeys);

    // Compared as key SETS and not as one field, so a future column added to `Present::user()`
    // and forgotten in `ConversationSerialiser::users()` (or the reverse) fails here — rather
    // than presenting as a sync bug on every device except the one that typed it, which is the
    // failure this pair is capable of and the reason both shapes were edited in one commit.
    expect($deliveredKeys)->toBe($editedKeys)
        ->and($editedKeys)->toContain('about')
        // Same field, same value, from two hand-maintained shapes over one row.
        ->and($delivered['about'])->toBe($edited['about']);
});

/** The peer's entry in a delta's users rider, or null. */
function deliveredUser(array $payload, int $userId): ?array
{
    foreach ($payload['users'] as $user) {
        if ($user['id'] === $userId) {
            return $user;
        }
    }

    return null;
}
