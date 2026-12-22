<?php

declare(strict_types=1);

namespace App\Support;

use App\Exceptions\ApiException;
use Normalizer;

/**
 * The one gate a group title passes through.
 *
 * The rules are `BodyNormaliser`'s, reused rather than restated -- its three character classes
 * are `public const` on that class for exactly this reason, so "what counts as whitespace" and
 * "what counts as invisible" have one home.
 */
final class GroupTitle
{
    public const MAX_CODEPOINTS = 120;

    /** @throws ApiException 422 validation_failed, always permanent */
    public static function normalise(mixed $title): string
    {
        if (! is_string($title)) {
            self::reject('required');
        }

        // Rejected rather than stripped, exactly as a body is: a NUL is the classic truncation
        // attack against anything downstream that is C-string shaped.
        if (str_contains($title, "\0")) {
            self::reject('control_characters');
        }

        if (! mb_check_encoding($title, 'UTF-8')) {
            self::reject('encoding');
        }

        // Every line-break form collapses to one space before the controls are stripped, so
        // "a\r\nb" becomes "a b" and not "ab" -- dropping the break outright would silently
        // join two words.
        $value = (string) preg_replace('/[\r\n\x{0085}\x{2028}\x{2029}]+/u', ' ', $title);
        $value = (string) preg_replace(BodyNormaliser::CONTROLS, '', $value);

        $normalised = Normalizer::normalize($value, Normalizer::FORM_C);

        if (! is_string($normalised)) {
            self::reject('encoding');
        }

        $trimmed = (string) preg_replace(BodyNormaliser::TRIM, '', $normalised);

        if (preg_replace(BodyNormaliser::INVISIBLE, '', $trimmed) === '') {
            self::reject('empty');
        }

        if (mb_strlen($trimmed, 'UTF-8') > self::MAX_CODEPOINTS) {
            self::reject('too_long');
        }

        return $trimmed;
    }

    /** @throws ApiException */
    private static function reject(string $rule): never
    {
        throw ApiException::validation(['title' => [$rule]]);
    }
}
