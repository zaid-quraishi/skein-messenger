<?php

declare(strict_types=1);

use App\Support\ErrorCode;
use Illuminate\Support\Str;

it('refuses a request with no text at all', function () {
    ['token' => $token] = signIn('ravi@example.com', 'ravi_k');

    $response = test()->withToken($token)->getJson('/api/v1/search');

    $response->assertStatus(422);
    $response->assertJsonPath('error.code', 'validation_failed');
    $response->assertJsonPath('error.fields.text', ['The text field is required.']);
});

it('refuses whitespace-only text', function (string $text) {
    ['token' => $token] = signIn('ravi@example.com', 'ravi_k');

    /*
     * Refused by the `required` rule rather than by the action's own guard: Laravel's global
     * `TrimStrings` + `ConvertEmptyStringsToNull` reach a whitespace-only value first and turn
     * it into a missing one. Both roads end at the same 422 `validation_failed` with a `text`
     * field, which is what a client branches on -- so the assertion is on the CODE and the
     * field, not on which of the two produced it.
     */
    $response = searchApi($token, $text);

    $response->assertStatus(422);
    $response->assertJsonPath('error.code', 'validation_failed');

    expect($response->json('error.fields.text'))->toBeArray()->not->toBeEmpty();
})->with([
    'the empty string' => [''],
    'one space' => [' '],
    'five hundred spaces' => [str_repeat(' ', 500)],
    'tabs and newlines' => ["\t\n \r\n"],
]);

it('refuses text that survives validation and still yields no token', function () {
    ['token' => $token] = signIn('ravi@example.com', 'ravi_k');

    $response = test()->withToken($token)->getJson('/api/v1/search?text=%C3%28');

    $response->assertStatus(422);
    $response->assertJsonPath('error.code', 'validation_failed');
    $response->assertJsonPath('error.fields.text', ['required']);
});

it('refuses a malformed date bound', function (string $parameter, string $value) {
    ['token' => $token] = signIn('ravi@example.com', 'ravi_k');

    $response = searchApi($token, 'cheese', [$parameter => $value]);

    $response->assertStatus(422);
    $response->assertJsonPath('error.code', 'validation_failed');
})->with([
    'before, nonsense' => ['before', 'not-a-date'],
    'after, nonsense' => ['after', 'not-a-date'],
    'before, an impossible day' => ['before', '2026-13-45'],
    'after, an impossible day' => ['after', '2026-02-30'],
    'before, a bare word' => ['before', 'yesterdayish'],
]);

it('accepts every legal spelling of an instant', function (string $value) {
    ['token' => $token] = signIn('ravi@example.com', 'ravi_k');

    // The client resolves a calendar day to an instant in the DEVICE's time zone before it
    // ever reaches here, so the server holds no notion of a user's day -- and needs to accept
    // whatever legal instant arrives.
    searchApi($token, 'cheese', ['before' => $value])->assertOk();
})->with([
    'the wire shape' => ['2026-08-01T00:00:00.000Z'],
    'with an offset' => ['2026-08-01T00:00:00+05:30'],
    'a bare date' => ['2026-08-01'],
    'a postgres timestamp' => ['2026-08-01 00:00:00+00'],
]);

it('clamps an over-large limit instead of refusing it', function () {
    ['token' => $token] = signIn('ravi@example.com', 'ravi_k');

    searchApi($token, 'cheese', ['limit' => 100_000])->assertOk();
    searchApi($token, 'cheese', ['limit' => (int) config('skein.search.limit_max') + 1])->assertOk();
});

it('returns 200 for every query a user can actually type', function (string $text) {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $term = 'zqr'.Str::lower(Str::random(12));

    send($ravi, $cid, "a harmless body {$term}")->assertCreated();

    /*
     * The sanitiser's end-to-end proof. The endpoint never receives tsquery -- it receives
     * words and builds one -- so there is no input that can reach `to_tsquery` as syntax. A
     * user typing `foo & bar'` gets results, not a 500, and never a 422 either: the query is
     * not refused for its GRAMMAR.
     */
    $response = searchApi($ravi, $text);

    $response->assertOk();
    expect($response->json('results'))->toBeArray();
})->with([
    'a trailing bare apostrophe' => ["cheese'"],
    'an ampersand between terms' => ["foo & bar'"],
    'tsquery negation and grouping' => ['!(a|b)'],
    'a lone backslash' => ['\\'],
    'a backslash then a quote' => ["\\\\'"],
    'a doubled prefix marker' => ['a:*:*'],
    'nothing but apostrophes' => ["''''"],
    'a lone ampersand' => ['&'],
    'a phrase operator' => ['a <-> b'],
    'nothing but punctuation' => ['!@#$%^&*()'],
    'an emoji' => ['👍'],
    'a CJK string' => ['你好世界'],
]);

it('returns 200 for a 4096-character token', function () {
    ['token' => $token] = signIn('ravi@example.com', 'ravi_k');

    // Built here rather than in the dataset above: Pest prints a dataset's values into every
    // test name.
    searchApi($token, str_repeat('a', 4096))->assertOk();
});

it('adds no ErrorCode case of its own', function () {
    /*
     * Every refusal this endpoint can produce is `validation_failed`, which the register
     * already carries and which the client's `classify()` already maps to Terminal. A new code
     * would need a new client branch, a new outbox classification, and a new row in the error
     * table -- for a read that has exactly one way to be wrong.
     */
    foreach (ErrorCode::cases() as $case) {
        expect($case->value)->not->toContain('search');
        expect($case->value)->not->toContain('query');
        expect($case->value)->not->toContain('tsquery');
    }

    expect(ErrorCode::ValidationFailed->status())->toBe(422);
});

it('never answers a 500 for anything the sanitiser can produce', function () {
    ['token' => $token] = signIn('ravi@example.com', 'ravi_k');

    // Every operator combination at once, in the one request, with an unresolvable filter set
    // beside them.
    $response = searchApi($token, "foo & bar' !(a|b) 'quoted' \\ :*", [
        'conversation_id' => 9_999_999,
        'from_user_id' => 9_999_999,
        'has_link' => 1,
        'before' => '2026-08-01T00:00:00.000Z',
        'after' => '2026-01-01T00:00:00.000Z',
        'cursor' => 1,
        'limit' => 50,
    ]);

    $response->assertOk();
    expect($response->json('results'))->toBe([]);
});
