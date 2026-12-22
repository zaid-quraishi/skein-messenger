<?php

declare(strict_types=1);

namespace App\Support;

use App\Exceptions\ApiException;
use Normalizer;

/** The one gate a group description passes through. */
final class GroupDescription
{
    /** The `conversations.description` varchar bound, restated as the rule. */
    public const MAX_CODEPOINTS = 2048;

    /**
     * @return string|null null means "no description" -- the caller stores it
     *
     * @throws ApiException 422 validation_failed, always permanent
     */
    public static function normalise(mixed $description): ?string
    {
        if ($description === null) {
            return null;
        }

        if (! is_string($description)) {
            self::reject('invalid');
        }

        if (str_contains($description, "\0")) {
            self::reject('control_characters');
        }

        if (! mb_check_encoding($description, 'UTF-8')) {
            self::reject('encoding');
        }

        // Every line-break form becomes one `\n` BEFORE the control strip, whose class already
        // spares tab and line feed; runs of breaks collapse so a description cannot be forty
        // blank lines tall.
        $value = (string) preg_replace('/(?:\r\n|[\r\x{0085}\x{2028}\x{2029}])/u', "\n", $description);
        $value = (string) preg_replace('/\n{3,}/u', "\n\n", $value);
        $value = (string) preg_replace(BodyNormaliser::CONTROLS, '', $value);

        $normalised = Normalizer::normalize($value, Normalizer::FORM_C);

        if (! is_string($normalised)) {
            self::reject('encoding');
        }

        $trimmed = (string) preg_replace(BodyNormaliser::TRIM, '', $normalised);

        if (preg_replace(BodyNormaliser::INVISIBLE, '', $trimmed) === '') {
            return null;
        }

        if (mb_strlen($trimmed, 'UTF-8') > self::MAX_CODEPOINTS) {
            self::reject('too_long');
        }

        return $trimmed;
    }

    /** @throws ApiException */
    private static function reject(string $rule): never
    {
        throw ApiException::validation(['description' => [$rule]]);
    }
}
