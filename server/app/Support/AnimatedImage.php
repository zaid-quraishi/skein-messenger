<?php

declare(strict_types=1);

namespace App\Support;

use RuntimeException;

/**
 * Step 9's other branch: a byte-level container walker for an animated GIF or an animated WebP.
 */
final class AnimatedImage
{
    private const GIF_SIGNATURES = ['GIF87a', 'GIF89a'];

    private const GIF_TRAILER = "\x3B";

    /** The only two application extensions a GIF animation needs. */
    private const KEPT_APPLICATIONS = ['NETSCAPE2.0', 'ANIMEXTS1.0'];

    private const WEBP_ICC_BIT = 0x20;

    private const WEBP_EXIF_BIT = 0x08;

    private const WEBP_XMP_BIT = 0x04;

    private const WEBP_ANIM_BIT = 0x02;

    /**
     * Reads only the header, never the frames: `RIFF`/`WEBP`/`VP8X` and the one flags byte the
     * animation bit lives in (file offset 20). This is what `CreateAttachment::kind()`'s
     * caller uses to decide routing -- GIF always comes here, a still WebP never does, and
     * this is the test that tells the two WebPs apart -- so it must cost nothing close to a
     * full parse.
     */
    public static function isAnimatedWebp(string $path): bool
    {
        $handle = @fopen($path, 'rb');

        if ($handle === false) {
            return false;
        }

        try {
            $head = fread($handle, 30);
        } finally {
            fclose($handle);
        }

        if ($head === false || strlen($head) < 21) {
            return false;
        }

        if (substr($head, 0, 4) !== 'RIFF' || substr($head, 8, 4) !== 'WEBP') {
            return false;
        }

        if (substr($head, 12, 4) !== 'VP8X') {
            return false;
        }

        return (ord($head[20]) & self::WEBP_ANIM_BIT) !== 0;
    }

    /**
     * The whole walk. `$mime` is one of the two families `CreateAttachment` routes here --
     * `image/gif` or `image/webp` -- and is never re-sniffed.
     *
     * @return array{bytes: string, frames: int, width: int, height: int}
     *
     * @throws RuntimeException on any structural defect; see the class docblock
     */
    public static function strip(string $path, string $mime): array
    {
        $bytes = file_get_contents($path);

        if ($bytes === false) {
            throw new RuntimeException('could not read the file');
        }

        return $mime === 'image/gif' ? self::stripGif($bytes) : self::stripWebp($bytes);
    }

    /** @return array{bytes: string, frames: int, width: int, height: int} */
    private static function stripGif(string $bytes): array
    {
        $len = strlen($bytes);
        $pos = 0;

        $header = self::take($bytes, $pos, $len, 6);

        if (! in_array($header, self::GIF_SIGNATURES, true)) {
            throw new RuntimeException('not a GIF');
        }

        $screen = self::take($bytes, $pos, $len, 7);
        $width = self::u16le(substr($screen, 0, 2));
        $height = self::u16le(substr($screen, 2, 2));

        if ($width === 0 || $height === 0) {
            throw new RuntimeException('zero-sized logical screen');
        }

        $out = $header.$screen;
        $packed = ord($screen[4]);

        if (($packed & 0x80) !== 0) {
            $out .= self::take($bytes, $pos, $len, self::colorTableSize($packed));
        }

        $frames = 0;

        while (true) {
            if ($pos >= $len) {
                // The file ended cleanly right after a complete block: not a refusal, just a
                // trailer nobody wrote.
                $out .= self::GIF_TRAILER;
                break;
            }

            $marker = $bytes[$pos];
            $pos++;

            if ($marker === self::GIF_TRAILER) {
                // Bytes after the trailer are dropped by simply never being read: the loop
                // ends here.
                $out .= self::GIF_TRAILER;
                break;
            }

            if ($marker === "\x21") {
                $out .= self::extensionBlock($bytes, $pos, $len);

                continue;
            }

            if ($marker === "\x2C") {
                $out .= self::imageBlock($bytes, $pos, $len, $width, $height);
                $frames++;

                continue;
            }

            throw new RuntimeException('unrecognised GIF block');
        }

        if ($frames === 0) {
            throw new RuntimeException('no frames');
        }

        return ['bytes' => $out, 'frames' => $frames, 'width' => $width, 'height' => $height];
    }

    private static function colorTableSize(int $packed): int
    {
        return 3 * (2 ** (($packed & 0x07) + 1));
    }

    /**
     * `0x21` was already consumed. Returns the whole extension's bytes (label onward) when it
     * should be kept, or `''` when it should be dropped -- either way the cursor has walked
     * past all of it.
     */
    private static function extensionBlock(string $bytes, int &$pos, int $len): string
    {
        $label = self::take($bytes, $pos, $len, 1);
        $body = self::readSubBlocks($bytes, $pos, $len);

        if ($label === "\xF9") {
            return "\x21".$label.$body;
        }

        if ($label === "\xFF") {
            $identifier = self::firstSubBlock($body);

            return in_array($identifier, self::KEPT_APPLICATIONS, true) ? "\x21".$label.$body : '';
        }

        // Comment (0xFE), plain text (0x01), and any label this parser does not know: dropped,
        // having still been walked correctly above.
        return '';
    }

    /**
     * `0x2C` was already consumed. Descriptor, optional local colour table, LZW minimum code
     * size, image data -- kept whole, after checking the frame's rectangle lies inside the
     * logical screen.
     */
    private static function imageBlock(string $bytes, int &$pos, int $len, int $screenWidth, int $screenHeight): string
    {
        $descriptor = self::take($bytes, $pos, $len, 9);
        $left = self::u16le(substr($descriptor, 0, 2));
        $top = self::u16le(substr($descriptor, 2, 2));
        $imageWidth = self::u16le(substr($descriptor, 4, 2));
        $imageHeight = self::u16le(substr($descriptor, 6, 2));
        $packed = ord($descriptor[8]);

        if ($left + $imageWidth > $screenWidth || $top + $imageHeight > $screenHeight) {
            throw new RuntimeException('frame outside the logical screen');
        }

        $block = "\x2C".$descriptor;

        if (($packed & 0x80) !== 0) {
            $block .= self::take($bytes, $pos, $len, self::colorTableSize($packed));
        }

        $block .= self::take($bytes, $pos, $len, 1); // LZW minimum code size
        $block .= self::readSubBlocks($bytes, $pos, $len);

        return $block;
    }

    /**
     * The one shape every GIF extension body and every image's compressed data share: a series
     * of length-prefixed sub-blocks (1-255 bytes each), terminated by a zero-length one.
     * Returns every byte consumed, size bytes and terminator included, so the caller can
     * decide to keep or drop the whole thing without re-parsing it.
     */
    private static function readSubBlocks(string $bytes, int &$pos, int $len): string
    {
        $out = '';

        while (true) {
            $sizeByte = self::take($bytes, $pos, $len, 1);
            $out .= $sizeByte;
            $size = ord($sizeByte);

            if ($size === 0) {
                return $out;
            }

            $out .= self::take($bytes, $pos, $len, $size);
        }
    }

    /** The first sub-block's own bytes, stripped of its own length prefix. */
    private static function firstSubBlock(string $subBlocks): string
    {
        if ($subBlocks === '') {
            return '';
        }

        return substr($subBlocks, 1, ord($subBlocks[0]));
    }

    /** @return array{bytes: string, frames: int, width: int, height: int} */
    private static function stripWebp(string $bytes): array
    {
        $len = strlen($bytes);
        $pos = 0;

        if (self::take($bytes, $pos, $len, 4) !== 'RIFF') {
            throw new RuntimeException('not a RIFF container');
        }

        self::take($bytes, $pos, $len, 4); // the declared size; rewritten below from what survives

        if (self::take($bytes, $pos, $len, 4) !== 'WEBP') {
            throw new RuntimeException('not a WebP');
        }

        $chunks = '';
        $frames = 0;
        $width = null;
        $height = null;

        while ($pos < $len) {
            $fourCc = self::take($bytes, $pos, $len, 4);
            $sizeBytes = self::take($bytes, $pos, $len, 4);
            $size = self::u32le($sizeBytes);
            $payload = self::take($bytes, $pos, $len, $size);
            $pad = $size % 2 === 1 ? self::take($bytes, $pos, $len, 1) : '';

            if ($fourCc === 'VP8X') {
                if ($size !== 10) {
                    throw new RuntimeException('malformed VP8X chunk');
                }

                $flags = ord($payload[0]) & ~(self::WEBP_ICC_BIT | self::WEBP_EXIF_BIT | self::WEBP_XMP_BIT);
                $payload[0] = chr($flags);

                $width = self::u24le(substr($payload, 4, 3)) + 1;
                $height = self::u24le(substr($payload, 7, 3)) + 1;

                $chunks .= $fourCc.$sizeBytes.$payload.$pad;

                continue;
            }

            if ($fourCc === 'ANIM') {
                $chunks .= $fourCc.$sizeBytes.$payload.$pad;

                continue;
            }

            if ($fourCc === 'ANMF') {
                if ($width === null || $height === null) {
                    throw new RuntimeException('ANMF before VP8X');
                }

                // Frame X (3), Frame Y (3), Frame Width Minus One (3), Frame Height Minus One
                // (3), Frame Duration (3), a flags byte, then the frame's own nested chunks --
                // copied whole.
                if (strlen($payload) < 16) {
                    throw new RuntimeException('malformed ANMF chunk');
                }

                $frameX = self::u24le(substr($payload, 0, 3)) * 2;
                $frameY = self::u24le(substr($payload, 3, 3)) * 2;
                $frameWidth = self::u24le(substr($payload, 6, 3)) + 1;
                $frameHeight = self::u24le(substr($payload, 9, 3)) + 1;

                if ($frameX + $frameWidth > $width || $frameY + $frameHeight > $height) {
                    throw new RuntimeException('frame outside the canvas');
                }

                $chunks .= $fourCc.$sizeBytes.$payload.$pad;
                $frames++;

                continue;
            }

            // ICCP, EXIF, 'XMP ', and any chunk this parser does not recognise: dropped, the
            // cursor having already walked past it.
        }

        if ($width === null || $height === null) {
            throw new RuntimeException('no VP8X chunk');
        }

        if ($frames === 0) {
            throw new RuntimeException('no frames');
        }

        $body = 'WEBP'.$chunks;

        return [
            'bytes' => 'RIFF'.self::packU32le(strlen($body)).$body,
            'frames' => $frames,
            'width' => $width,
            'height' => $height,
        ];
    }

    // Shared byte-cursor helpers. Every read goes through `take()`, so a length that runs past
    // the end of the file is a `RuntimeException` from one place rather than an unchecked
    // `substr()` returning short bytes.

    private static function take(string $bytes, int &$pos, int $len, int $n): string
    {
        if ($n < 0 || $pos + $n > $len) {
            throw new RuntimeException('truncated block');
        }

        $chunk = substr($bytes, $pos, $n);
        $pos += $n;

        return $chunk;
    }

    private static function u16le(string $two): int
    {
        return unpack('v', $two)[1];
    }

    private static function u24le(string $three): int
    {
        return ord($three[0]) | (ord($three[1]) << 8) | (ord($three[2]) << 16);
    }

    private static function u32le(string $four): int
    {
        return unpack('V', $four)[1];
    }

    private static function packU32le(int $value): string
    {
        return pack('V', $value);
    }
}
