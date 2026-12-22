<?php

declare(strict_types=1);

namespace App\Support;

use Intervention\Image\Drivers\Gd\Driver as GdDriver;
use Intervention\Image\Encoders\JpegEncoder;
use Intervention\Image\Encoders\PngEncoder;
use Intervention\Image\Encoders\WebpEncoder;
use Intervention\Image\ImageManager;
use Intervention\Image\Interfaces\EncoderInterface;
use Throwable;

/** Step 9 of the upload pipeline: decode, orient, bound, re-encode. */
final class ImageProcessor
{
    /**
     * The three families this server re-encodes.
     *
     * @var list<string>
     */
    public const FAMILIES = ['image/jpeg', 'image/png', 'image/webp'];

    public static function isImage(string $mime): bool
    {
        return in_array($mime, self::FAMILIES, true);
    }

    /**
     * Decode, apply the EXIF orientation to the PIXELS, bound the longest edge, and re-encode
     * in the same format family.
     *
     * `$maxEdge` null means "do not resize" -- the thumbnail path, whose bound is a refusal
     * rather than a scale.
     *
     * @return array{bytes: string, width: int, height: int}
     *
     * @throws Throwable when the bytes do not decode or the encode fails; the
     *                   caller turns that into a permanent 422, because
     *                   identical bytes cannot start decoding later
     */
    public static function reencode(string $path, string $mime, ?int $maxEdge): array
    {
        $image = (new ImageManager(GdDriver::class))->decodePath($path)->orient();

        if ($maxEdge !== null) {
            $image = $image->scaleDown(width: $maxEdge, height: $maxEdge);
        }

        return [
            'bytes' => (string) $image->encode(self::encoder($mime)),
            'width' => $image->width(),
            'height' => $image->height(),
        ];
    }

    /**
     * Centre-crop to a square of `$edge` and re-encode in the same format family. The avatar
     * path, and only the avatar path.
     *
     * `cover()` is centre-crop-and-scale in one call, which is why this is six lines rather
     * than a crop-then-scale pair with its own rounding bugs: the hand-rolled version has to
     * compute the largest centred square of the source, crop it, then scale that to the edge,
     * and every one of those steps is an integer division somebody eventually gets wrong by a
     * pixel on one axis.
     *
     * @return array{bytes: string, width: int, height: int}
     *
     * @throws Throwable when the bytes do not decode or the encode fails; the
     *                   caller turns that into a permanent 422, on `reencode()`'s
     *                   own grounds that identical bytes cannot start decoding
     *                   later
     */
    public static function square(string $path, string $mime, int $edge): array
    {
        $image = (new ImageManager(GdDriver::class))
            ->decodePath($path)
            ->orient()
            ->cover($edge, $edge);

        return [
            'bytes' => (string) $image->encode(self::encoder($mime)),
            'width' => $image->width(),
            'height' => $image->height(),
        ];
    }

    /**
     * Chosen from the SNIFFED type, never from a declared one or a filename -- the same trust
     * boundary the kind is derived across.
     */
    private static function encoder(string $mime): EncoderInterface
    {
        $quality = (int) config('skein.media.image_quality');

        return match ($mime) {
            'image/png' => new PngEncoder,
            'image/webp' => new WebpEncoder(quality: $quality, strip: true),
            // JPEG is the default rather than a fourth arm because `isImage()` gates every
            // caller: an unreachable `default =>` throw would be untestable, and a `match`
            // without one is a fatal UnhandledMatch.
            default => new JpegEncoder(quality: $quality, strip: true),
        };
    }
}
