<?php

declare(strict_types=1);

namespace App\Support;

/**
 * One operator-supplied env line turned into the Android build number `/config` publishes.
 */
final class BuildNumber
{
    /**
     * Play's documented ceiling for `versionCode`. A number above it names no artefact that
     * could ever be installed, so it is a typo rather than a policy.
     */
    public const MAX = 2_100_000_000;

    /**
     * The build number an operator meant, or null if they did not state one.
     *
     * Null covers every unusable input on purpose — unset, empty, non-numeric, fractional,
     * zero, negative, and above [MAX] — because each of them means the same thing to every
     * caller: this deployment has not said a number, so nothing may be decided from it.
     */
    public static function parse(?string $line): ?int
    {
        $value = trim((string) $line);

        /*
         * `ctype_digit` rather than `is_numeric`, and that is the whole guard. `is_numeric`
         * accepts `"14.2"`, `"1e3"`, `" 14"` and `"+14"`, all of which `(int)` then converts
         * to something — 14, 1000, 14, 14 — that the operator may not have meant. A build
         * number is digits.
         */
        if ($value === '' || ! ctype_digit($value)) {
            return null;
        }

        $build = (int) $value;

        return $build >= 1 && $build <= self::MAX ? $build : null;
    }
}
