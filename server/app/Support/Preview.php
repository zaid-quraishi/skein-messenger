<?php

declare(strict_types=1);

namespace App\Support;

/**
 * The chat-list preview.
 *
 * Non-text kinds and deletions need a stable, language-neutral marker that the reading client
 * localises.
 */
final class Preview
{
    public const MARKER = "\u{0001}";

    public const DELETED = self::MARKER.'deleted';

    public const VOICE = self::MARKER.'voice';

    /*
     * The three media markers. One per attachment kind, so a chat list distinguishes a photo
     * from a voice note without reading any message.
     */

    public const IMAGE = self::MARKER.'image';

    public const VIDEO = self::MARKER.'video';

    public const DOCUMENT = self::MARKER.'document';

    public const GIF = self::MARKER.'gif';

    /**
     * The chat-list preview for a server-authored event: the marker followed by the kind, e.g.
     * "\u{0001}member_added".
     */
    public static function systemMarker(string $kind): string
    {
        return self::MARKER.$kind;
    }

    /**
     * The chat-list preview for a message carrying an attachment: the kind's marker, then the
     * caption where one was sent, then nothing.
     *
     * A single space separates the marker from the caption, and that is the whole of the
     * grammar: no marker contains one, and a caption cannot begin or end with whitespace
     * because `BodyNormaliser` trimmed it.
     */
    public static function forKind(string $kind, ?string $caption = null): string
    {
        $marker = self::MARKER.$kind;

        return self::of($caption === null || $caption === '' ? $marker : $marker.' '.$caption);
    }

    /**
     * Expects an already-normalised body. Line breaks collapse to single spaces -- a chat-list
     * row is one line -- and the result is cut on a code point boundary, so no partial
     * character sequence is ever produced.
     */
    public static function of(string $normalisedBody): string
    {
        $flattened = (string) preg_replace('/\n+/u', ' ', $normalisedBody);

        return mb_substr($flattened, 0, (int) config('skein.preview_max_chars'), 'UTF-8');
    }
}
