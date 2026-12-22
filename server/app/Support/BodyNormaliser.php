<?php

declare(strict_types=1);

namespace App\Support;

use App\Exceptions\ApiException;
use Normalizer;

/** The one gate a message body passes through. */
final class BodyNormaliser
{
    /*
     * The three character classes are public because `GroupTitle` applies the same rules to a
     * group title, and "what counts as whitespace" and "what counts as invisible" must have
     * ONE home. A second copy over there would be two specifications of one fact, free to
     * drift the moment either changes.
     */

    /** Whitespace for trimming: ASCII plus every Unicode separator. */
    public const TRIM = '/^[\p{Z}\s]+|[\p{Z}\s]+$/u';

    public const CONTROLS = '/[\x{0001}-\x{0008}\x{000B}\x{000C}\x{000E}-\x{001F}\x{007F}]/u';

    /** Zero-width characters carry no visible content of their own. */
    public const INVISIBLE = '/[\p{Z}\s\x{200B}-\x{200F}\x{2060}-\x{2064}\x{FEFF}]/u';

    /**
     * A `text` body, which is required: every rejection above applies and an empty result is
     * one of them.
     *
     * @throws ApiException 422 validation_failed, always permanent
     */
    public static function normalise(mixed $body): string
    {
        return (string) self::clean($body, required: true);
    }

    /**
     * A `media` message's caption, which is optional.
     *
     * This is the same validator, with one bit flipped.
     *
     * @throws ApiException 422 validation_failed, always permanent
     */
    public static function caption(mixed $caption): ?string
    {
        if ($caption === null) {
            return null;
        }

        return self::clean($caption, required: false);
    }

    /** The one NFC call in the system. */
    public static function nfc(string $value): ?string
    {
        $normalised = Normalizer::normalize($value, Normalizer::FORM_C);

        return is_string($normalised) ? $normalised : null;
    }

    /** @throws ApiException 422 validation_failed, always permanent */
    private static function clean(mixed $body, bool $required): ?string
    {
        if (! is_string($body)) {
            self::reject('required');
        }

        if (str_contains($body, "\0")) {
            self::reject('control_characters');
        }

        if (! mb_check_encoding($body, 'UTF-8')) {
            self::reject('encoding');
        }

        $value = str_replace("\r\n", "\n", $body);
        $value = (string) preg_replace(self::CONTROLS, '', $value);

        $value = str_replace("\r", "\n", $value);

        $normalised = self::nfc($value);

        if ($normalised === null) {
            self::reject('encoding');
        }

        $trimmed = (string) preg_replace(self::TRIM, '', $normalised);

        if (preg_replace(self::INVISIBLE, '', $trimmed) === '') {
            if (! $required) {
                // Absent, not the empty string: `messages.body` is nullable and a caption that
                // is present-but-blank is indistinguishable from one that was never sent, so
                // storing it as one value means the preview and the renderer have one case
                // rather than two.
                return null;
            }

            self::reject('empty');
        }

        if (mb_strlen($trimmed, 'UTF-8') > (int) config('skein.body_max_codepoints')) {
            self::reject('too_long');
        }

        return $trimmed;
    }

    /** @throws ApiException */
    private static function reject(string $rule): never
    {
        throw ApiException::validation(['body' => [$rule]]);
    }
}
