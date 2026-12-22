<?php

declare(strict_types=1);

namespace App\Support;

use App\Exceptions\ApiException;

/**
 * The one gate a reaction's emoji passes through.
 *
 * A byte-bounded, control-stripped, non-empty string.
 */
final class EmojiNormaliser
{
    /**
     * The bound, in bytes after normalisation, mirroring `reactions_emoji_bounded`'s
     * `octet_length(emoji) BETWEEN 1 AND 64`. Bytes are what the column costs and what the
     * CHECK measures, so measuring anything else here would let the two disagree.
     *
     * It lives beside the CHECK that enforces it rather than in `config/skein.php`, for the
     * reason the per-kind media caps do: it is the same class of protocol constant as
     * `body_max_codepoints` -- a value the client also enforces, that changing on the server
     * alone would break -- and "might need changing under load" is not true of it.
     */
    public const MAX_BYTES = 64;

    /**
     * Any Unicode control, any format character (`Cf` -- which is every bidi override and
     * embedding, `U+202A`-`U+202E`, `U+2066`-`U+2069`, the directional marks, and every
     * zero-width character), and the line and paragraph separators (`Zl`, `Zp`).
     *
     * Minus the two carve-outs, which are legal inside an emoji sequence:
     *
     * U+200D zero WIDTH JOINER -- `Cf`, and the joint in every family, couple and profession
     * sequence U+E0020-U+E007F the TAG characters -- `Cf`, and the entire body of a subdivision
     * flag (🏴󠁧󠁢󠁳󠁣󠁴󠁿), U+E007F CANCEL TAG being its mandatory terminator
     */
    public const FORBIDDEN = '/(?!\x{200D})(?![\x{E0020}-\x{E007F}])[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u';

    /** @throws ApiException 422 validation_failed, always permanent */
    public static function normalise(mixed $emoji): string
    {
        if (! is_string($emoji)) {
            self::reject('required');
        }

        // NFC first, and before any `/u` pattern runs.
        $value = BodyNormaliser::nfc($emoji);

        if ($value === null) {
            self::reject('encoding');
        }

        // Empty, whitespace-only, or nothing but zero-width characters -- one question, asked
        // through `BodyNormaliser`'s own constant, which is public precisely so "what counts as
        // invisible" has one home. The value itself is NOT trimmed: this is a test, not a
        // transformation, and what reaches the column is what the client sent (normalised).
        // Note the constant's `200B-200F` range covers ZWJ, so a lone joiner is empty here even
        // though the character class admits it -- which is right: it renders as nothing.
        if (preg_replace(BodyNormaliser::INVISIBLE, '', $value) === '') {
            self::reject('empty');
        }

        if (strlen($value) > self::MAX_BYTES) {
            self::reject('too_long');
        }

        if (preg_match(self::FORBIDDEN, $value) === 1) {
            self::reject('control_characters');
        }

        return $value;
    }

    /** @throws ApiException */
    private static function reject(string $rule): never
    {
        throw ApiException::validation(['emoji' => [$rule]]);
    }
}
