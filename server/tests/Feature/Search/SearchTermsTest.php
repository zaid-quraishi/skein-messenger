<?php

declare(strict_types=1);

use App\Support\SearchTerms;
use Illuminate\Support\Facades\DB;

/*
 * The sanitiser cannot produce a parse error
 *
 * Property-style, against the real database. A unit test asserting the shape of the string
 * `toTsQuery()` returns would assert our belief about tsquery syntax; feeding it to
 * `to_tsquery('simple', …)` asserts Postgres's.
 */

/**
 * Runs a raw query the whole way: tokens -> tsquery text -> `to_tsquery`, and then through
 * `@@` against a real tsvector so the value is exercised as a query rather than merely parsed.
 *
 * Prefixed `searchTerms` deliberately: a helper declared in a test file is visible to every
 * file loaded into the same process, which under `--parallel` is an arbitrary subset. A bare
 * `execute()` here would be a landmine.
 *
 * @return array{tsq: string, parsed: ?string}
 */
function searchTermsExecute(string $raw): array
{
    $tokens = SearchTerms::tokens($raw);
    $tsq = SearchTerms::toTsQuery($tokens);

    if ($tokens === []) {
        return ['tsq' => $tsq, 'parsed' => null];
    }

    $row = DB::selectOne(<<<'SQL'
        SELECT to_tsquery('simple', :tsq)::text AS parsed,
               to_tsvector('simple', :body) @@ to_tsquery('simple', :tsq2) AS matched
    SQL, ['tsq' => $tsq, 'tsq2' => $tsq, 'body' => 'a harmless body']);

    return ['tsq' => $tsq, 'parsed' => (string) $row->parsed];
}

it('turns every hostile input into a query Postgres accepts', function (string $raw) {
    // No exception is the assertion. `to_tsquery` raises SQLSTATE 42601 on a syntax error,
    // which would surface here as a QueryException.
    $result = searchTermsExecute($raw);

    expect($result['tsq'])->toBeString();
})->with([
    'a bare ampersand inside a term' => ["foo & bar'"],
    'tsquery operators' => ['!(a|b)'],
    'a doubled prefix marker' => ['a:*:*'],
    'nothing but apostrophes' => ["''''"],
    'a lone backslash' => ['\\'],
    'a backslash then a quote' => ["\\\\'"],
    'a lone ampersand' => ['&'],
    'a lone pipe' => ['|'],
    'a lone bang' => ['!'],
    'an unbalanced paren' => ['('],
    'a lone colon' => [':'],
    'nothing but punctuation' => ['!@#$%^&*()<>?,./;[]{}'],
    'a phrase operator' => ['a <-> b'],
    'an emoji' => ['👍'],
    'a ZWJ emoji sequence' => ['👨‍👩‍👧‍👦'],
    'CJK' => ['你好世界'],
    'Cyrillic' => ['привет мир'],
    'Devanagari' => ['नमस्ते दुनिया'],
    'Arabic' => ['مرحبا بالعالم'],
]);

/*
 * The two long inputs are built in their own tests rather than written into the dataset above:
 * Pest prints a dataset's values into every test name, and a 4096-character literal there
 * makes the whole run unreadable.
 */
it('truncates a 4096-character token to the configured bound and still parses', function () {
    $raw = str_repeat('a', 4096);

    $tokens = SearchTerms::tokens($raw);

    expect($tokens)->toHaveCount(1);
    expect(mb_strlen($tokens[0]))->toBe((int) config('skein.search.term_max_chars'));

    $result = searchTermsExecute($raw);

    expect($result['parsed'])->toContain(str_repeat('a', 64));
});

it('caps the term list rather than refusing a paste', function () {
    $raw = implode(' ', array_map(static fn (int $i): string => "word{$i}", range(1, 40)));

    $tokens = SearchTerms::tokens($raw);

    expect($tokens)->toHaveCount((int) config('skein.search.max_terms'));
    expect($tokens[0])->toBe('word1');

    searchTermsExecute($raw);
});

it('produces no tokens at all for whitespace', function (string $raw) {
    expect(SearchTerms::tokens($raw))->toBe([]);
    expect(SearchTerms::toTsQuery([]))->toBe('');
})->with([
    'five hundred spaces' => [str_repeat(' ', 500)],
    'the empty string' => [''],
    'tabs and newlines' => ["\t\n\r\n\t"],
]);

/* The assertion that fails if somebody replaces quoting with a whitelist */

it('preserves every code point of a non-Latin query', function (string $raw, int $expectedTokens) {
    $tokens = SearchTerms::tokens($raw);

    expect($tokens)->toHaveCount($expectedTokens);

    // Code-point equality against the NFC form of the input, not a substring check: a
    // whitelist that dropped one combining mark would still pass a `toContain`, and Devanagari
    // and Arabic are exactly where that happens.
    $expected = preg_split('/\s+/u', (string) normalizer_normalize($raw, Normalizer::FORM_C), -1, PREG_SPLIT_NO_EMPTY);

    expect($tokens)->toBe($expected);

    // ...and they survive the escaper too, which is the half a `tokens()`-only test would
    // miss.
    $tsq = SearchTerms::toTsQuery($tokens);

    foreach ($tokens as $token) {
        expect($tsq)->toContain($token);
    }
})->with([
    'CJK' => ['你好世界', 1],
    'CJK, two words' => ['你好 世界', 2],
    'Cyrillic' => ['привет мир', 2],
    'Devanagari' => ['नमस्ते दुनिया', 2],
    'Arabic' => ['مرحبا بالعالم', 2],
    'an emoji' => ['👍', 1],
    'a ZWJ emoji sequence' => ['👨‍👩‍👧‍👦', 1],
    'mixed scripts' => ['café привет 世界', 3],
]);

it('finds a non-Latin body through the real index expression', function (string $body) {
    // The end-to-end statement of the same rule: the quoted lexeme the escaper produces
    // actually MATCHES the text it came from, through the exact expression
    // `messages_body_search_idx` is built on. A whitelist would return false here for every
    // row.
    $tsq = SearchTerms::toTsQuery(SearchTerms::tokens($body));

    $row = DB::selectOne(
        "SELECT to_tsvector('simple', :body) @@ to_tsquery('simple', :tsq) AS matched",
        ['body' => $body, 'tsq' => $tsq],
    );

    expect($row->matched)->toBeTrue();
})->with([
    'CJK' => ['你好世界'],
    'Cyrillic' => ['привет'],
    'Devanagari' => ['नमस्ते'],
    'Arabic' => ['مرحبا'],
    'Latin with diacritics' => ['café'],
]);

it('quotes and prefix-marks every token and ANDs them', function () {
    expect(SearchTerms::toTsQuery(['cheese', 'board']))->toBe("'cheese':* & 'board':*");
});

it('doubles the backslash before it doubles the quote', function () {
    // The order is not commutative: '' introduces no backslash, so escaping the quote first
    // and the backslash second would double the backslashes this step just wrote. One escaped
    // backslash, one escaped quote, in that order.
    expect(SearchTerms::toTsQuery(["a\\b'c"]))->toBe("'a\\\\b''c':*");
});

it('escapes a lone backslash into two', function () {
    expect(SearchTerms::toTsQuery(['\\']))->toBe("'\\\\':*");
});

it('matches a body containing an apostrophe through the escaper', function () {
    // The one bug a "close enough" shared escaper produces, asserted end to end.
    $tsq = SearchTerms::toTsQuery(SearchTerms::tokens("o'brien"));

    $row = DB::selectOne(
        "SELECT to_tsvector('simple', :body) @@ to_tsquery('simple', :tsq) AS matched",
        ['body' => "o'brien was here", 'tsq' => $tsq],
    );

    expect($row->matched)->toBeTrue();
});

it('normalises to NFC so a decomposed query matches a composed body', function () {
    // The corpus was NFC'd on the way in by BodyNormaliser. A search box that did not
    // normalise identically would match nothing for every user whose keyboard composes
    // differently -- silently.
    $decomposed = "cafe\u{0301}";
    $composed = "caf\u{00E9}";

    expect(SearchTerms::tokens($decomposed))->toBe([$composed]);

    $row = DB::selectOne(
        "SELECT to_tsvector('simple', :body) @@ to_tsquery('simple', :tsq) AS matched",
        ['body' => $composed, 'tsq' => SearchTerms::toTsQuery(SearchTerms::tokens($decomposed))],
    );

    expect($row->matched)->toBeTrue();
});
