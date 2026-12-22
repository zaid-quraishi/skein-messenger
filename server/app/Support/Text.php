<?php

declare(strict_types=1);

namespace App\Support;

/**
 * The character class this product refuses in every human-supplied label, in one definition.
 *
 * Three consumers now want it at three different bounds -- a display name at 50 code points, an
 * about text at 140, a document's filename at 255 -- and the bound is the only thing that
 * differs between them. The set itself is a SECURITY CONTROL, so it is shared rather than
 * copied: a second pattern meant to be identical to this one is a second pattern that will not
 * be, and the day they diverge is the day one surface accepts what the others refuse and nobody
 * is told.
 */
final class Text
{
    /**
     * The bidirectional controls, as a character-class FRAGMENT rather than a pattern: the two
     * marks (U+200E, U+200F), the embeddings and overrides (U+202A-U+202E) and the isolates
     * (U+2066-U+2069).
     */
    public const string BIDI = '\x{200E}\x{200F}\x{202A}-\x{202E}\x{2066}-\x{2069}';

    public const FORBIDDEN = '/[\p{Cc}\x{2028}\x{2029}\x{200B}-\x{200D}'.self::BIDI.'\x{2060}-\x{2064}\x{FEFF}]/u';

    public static function filename(mixed $value): ?string
    {
        if (! is_string($value) || ! mb_check_encoding($value, 'UTF-8')) {
            return null;
        }

        $stripped = (string) preg_replace(self::FORBIDDEN, '', $value);

        /*
         * `basename()` is deliberately NOT used: it treats `\` as a separator on Windows and
         * as an ordinary character everywhere else, so a Windows-shaped path would survive
         * intact on the deployment target. Both families, always, on every platform.
         */
        $bare = trim((string) preg_replace('#^.*[/\\\\]#u', '', $stripped));

        // A label containing only a traversal token is not a name. It is stored as absent
        // rather than refused, on the same rule the whole of this function follows: a filename
        // cannot cost a user their upload.
        if ($bare === '' || $bare === '.' || $bare === '..') {
            return null;
        }

        $max = (int) config('skein.media.filename_max');
        $length = mb_strlen($bare, 'UTF-8');

        if ($length <= $max) {
            return $bare;
        }

        /*
         * From the MIDDLE, so the extension survives: a truncation that ate it would turn a
         * label into a lie of a different kind, which is the one failure this whole function
         * exists to prevent.
         *
         * No ellipsis marker. It would be a server-authored character inside an otherwise
         * sender-authored string, and it would spend budget from the very name it claims to
         * describe.
         */
        $head = intdiv($max, 2);

        return mb_substr($bare, 0, $head, 'UTF-8').mb_substr($bare, -($max - $head), null, 'UTF-8');
    }
}
