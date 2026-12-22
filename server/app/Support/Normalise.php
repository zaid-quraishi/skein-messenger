<?php

declare(strict_types=1);

namespace App\Support;

use Normalizer;

/**
 * The one place an email address becomes its canonical form.
 *
 * Every limiter key, every `auth_codes` row and every `auth_events` row uses this form, so two
 * submissions that differ only in case or in a compatibility codepoint share one identity, one
 * attempt budget and one lockout.
 */
final class Normalise
{
    /**
     * Trim, NFKC, case-fold. The result is the stored form and the sole basis for uniqueness.
     */
    public static function email(mixed $value): string
    {
        if (! is_string($value)) {
            return '';
        }

        $trimmed = trim($value);

        if ($trimmed === '') {
            return '';
        }

        $normalised = Normalizer::normalize($trimmed, Normalizer::FORM_KC);

        if (! is_string($normalised)) {
            $normalised = $trimmed;
        }

        // MB_CASE_FOLD, not strtolower: full Unicode case folding is what makes the comparison
        // stable for non-ASCII local parts.
        return mb_convert_case($normalised, MB_CASE_FOLD, 'UTF-8');
    }
}
