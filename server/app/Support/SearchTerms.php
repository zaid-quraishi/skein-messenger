<?php

declare(strict_types=1);

namespace App\Support;

/**
 * The only producer of tsquery text in this codebase. Nothing else may concatenate into a
 * `to_tsquery()` argument.
 *
 * Two static methods, no state. Words in, one tsquery string out -- which is what makes `GET
 * /api/v1/search` structurally incapable of a tsquery parse error: the endpoint never receives
 * tsquery, it receives words and builds one. A user typing `foo & bar'` gets results, not a
 * 500.
 */
final class SearchTerms
{
    /**
     * Raw text in, bounded whitespace-free tokens out.
     *
     * NFC runs through `BodyNormaliser::nfc()` -- the one `Normalizer` call in the system --
     * for the reason `EmojiNormaliser` reaches through it too: a second
     * `Normalizer::normalize` in a second file is a second specification of one fact, free to
     * drift the moment either changes. It matters here because the corpus was normalised by
     * that same primitive on the way in, so a decomposed "é" typed into the search box must
     * become the composed "é" the index holds or it matches nothing.
     *
     * @return list<string>
     */
    public static function tokens(string $raw): array
    {
        $normalised = BodyNormaliser::nfc(trim($raw));

        if ($normalised === null) {
            return [];
        }

        $tokens = preg_split('/\s+/u', $normalised, -1, PREG_SPLIT_NO_EMPTY) ?: [];

        $bounded = array_map(
            static fn (string $token): string => mb_substr(
                $token,
                0,
                (int) config('skein.search.term_max_chars'),
            ),
            $tokens,
        );

        return array_slice(
            array_values(array_filter($bounded, static fn (string $token): bool => $token !== '')),
            0,
            (int) config('skein.search.max_terms'),
        );
    }

    /**
     * Tokens in, one `to_tsquery('simple', …)` argument out.
     *
     * Each token becomes a quoted lexeme with a prefix marker OUTSIDE the closing quote
     * (`'tok':*`), and the tokens are AND-ed. AND rather than OR because every additional word
     * a user types is meant to narrow, and it is also what makes `max_terms` a cheap cap
     * rather than a semantic change.
     *
     * @param  list<string>  $tokens
     */
    public static function toTsQuery(array $tokens): string
    {
        return implode(' & ', array_map(
            // Backslash FIRST, then the quote: '' introduces no backslash, so the order is not
            // commutative and reversing it double-escapes.
            static fn (string $token): string => "'".str_replace(
                ['\\', "'"],
                ['\\\\', "''"],
                $token,
            )."':*",
            $tokens,
        ));
    }
}
