<?php

declare(strict_types=1);

namespace App\Support;

/**
 * Display-name validation.
 *
 * Display names carry real human names, so the permitted set is broad: letters, marks, digits,
 * punctuation, symbols, spaces and emoji from any script.
 */
final class DisplayNames
{
    public const MAX_LENGTH = 50;

    public static function normalise(mixed $value): string
    {
        return is_string($value) ? trim($value) : '';
    }

    /** Expects the already-trimmed value. */
    public static function isValid(string $trimmed): bool
    {
        if ($trimmed === '') {
            return false;
        }

        $length = mb_strlen($trimmed, 'UTF-8');

        if ($length < 1 || $length > self::MAX_LENGTH) {
            return false;
        }

        return preg_match(Text::FORBIDDEN, $trimmed) !== 1;
    }
}
