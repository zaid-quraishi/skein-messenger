<?php

declare(strict_types=1);

namespace Tests\Feature\Attachments;

use Illuminate\Contracts\Filesystem\Filesystem;
use Illuminate\Http\UploadedFile;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;
use Tests\TestCase;

/**
 * Real bytes for the upload tests.
 *
 * Every fixture here is a genuine file of its format, not a `fake()` blob with a plausible
 * extension. That is the whole point: the pipeline under test decides what an upload IS by
 * sniffing magic bytes with `finfo` and by handing the file to GD, so a fixture that only
 * claims to be a JPEG would exercise the one code path -- the client's declaration -- that the
 * server is built to ignore.
 *
 * The EXIF builder is the reason this file is not four one-liners.
 */
final class MediaFixtures
{
    /** A real 4x3-component hash, 20 characters of base83. */
    public const BLURHASH = 'LEHV6nWB2yk8pyo0adR*';

    /**
     * `POST /api/v1/attachments` -- the multipart contract in one place: one JSON `meta` part,
     * a `file` part, and a `thumb` part for the visual kinds.
     *
     * `post()` rather than `postJson()`: the request is `multipart/form-data` and `meta` is a
     * string part, which is exactly how the Android client's `@Serializable` descriptor
     * arrives.
     *
     * @param  array<string, mixed>  $meta
     */
    public static function post(string $token, array $meta, ?UploadedFile $file, ?UploadedFile $thumb = null): TestResponse
    {
        $payload = ['meta' => json_encode($meta)];

        if ($file !== null) {
            $payload['file'] = $file;
        }

        if ($thumb !== null) {
            $payload['thumb'] = $thumb;
        }

        return self::request()->withToken($token)->post('/api/v1/attachments', $payload);
    }

    public static function request(): TestCase
    {
        return test()->withHeader('Accept', 'application/json');
    }

    /**
     * A well-formed `meta` for the given kind, with a fresh upload key. Tests override exactly
     * the field they are about and inherit a valid rest, so a failure names one cause.
     *
     * @param  array<string, mixed>  $overrides
     * @return array<string, mixed>
     */
    public static function meta(string $kind = 'image', array $overrides = []): array
    {
        $base = ['upload_key' => (string) Str::uuid(), 'kind' => $kind];

        $base += match ($kind) {
            'image' => ['blurhash' => self::BLURHASH],
            'video' => ['width' => 1920, 'height' => 1080, 'duration_ms' => 12_000, 'blurhash' => self::BLURHASH],
            'voice' => ['duration_ms' => 90_000],
            default => [],
        };

        return array_merge($base, $overrides);
    }

    /** The thumbnail a well-behaved client sends beside a visual original. */
    public static function thumb(int $width = 320, int $height = 240): UploadedFile
    {
        return self::upload(self::jpeg($width, $height), 'thumb.jpg', 'image/jpeg');
    }

    /** The disk the media pipeline writes to, whatever config points it at. */
    public static function disk(): Filesystem
    {
        return Storage::disk((string) config('skein.media.disk'));
    }

    /**
     * Every file the media pipeline has written, original and thumbnail alike.
     *
     * @return list<string>
     */
    public static function storedFiles(): array
    {
        return self::disk()->allFiles('att');
    }

    /**
     * A JPEG that DECLARES the given dimensions in its SOF0 marker and carries no pixel data
     * at all.
     *
     * `getimagesize()` reads that marker and nothing else, which is the entire reason the
     * decompression-bomb guard uses it: a genuine 60-megapixel fixture would need 240 MB to
     * construct, in a test asserting that the server never allocates it.
     */
    public static function jpegClaiming(int $width, int $height): string
    {
        return "\xFF\xD8"
            ."\xFF\xE0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00"
            ."\xFF\xC0\x00\x11\x08".pack('n', $height).pack('n', $width)
            ."\x03\x01\x22\x00\x02\x11\x01\x03\x11\x01"
            ."\xFF\xD9";
    }

    /** A JPEG of the given size, carrying no metadata whatsoever. */
    public static function jpeg(int $width = 40, int $height = 30): string
    {
        return self::encode($width, $height, 'imagejpeg');
    }

    public static function png(int $width = 40, int $height = 30): string
    {
        return self::encode($width, $height, 'imagepng');
    }

    public static function webp(int $width = 40, int $height = 30): string
    {
        return self::encode($width, $height, 'imagewebp');
    }

    /** A PNG with a genuinely transparent half. */
    public static function pngWithAlpha(int $width = 40, int $height = 30): string
    {
        $image = imagecreatetruecolor($width, $height);
        imagealphablending($image, false);
        imagesavealpha($image, true);
        imagefilledrectangle($image, 0, 0, $width, $height, imagecolorallocatealpha($image, 255, 0, 0, 0));
        imagefilledrectangle($image, 0, 0, intdiv($width, 2), $height, imagecolorallocatealpha($image, 0, 0, 0, 127));

        ob_start();
        imagepng($image);

        return (string) ob_get_clean();
    }

    /**
     * `exif_read_data()` on bytes held in memory, so an assertion can be made about a STORED
     * artefact without a second copy of it on the test's disk.
     *
     * @return array<string, mixed>
     */
    public static function exifOf(string $bytes): array
    {
        $path = self::write($bytes);

        return @exif_read_data($path) ?: [];
    }

    public static function jpegWithExif(int $width = 40, int $height = 30, int $orientation = 1): string
    {
        $jpeg = self::jpeg($width, $height);

        // Splice the APP1 segment immediately after SOI, where every decoder expects to find
        // it.
        return substr($jpeg, 0, 2).self::app1($orientation).substr($jpeg, 2);
    }

    /** A two-frame GIF89a with a NETSCAPE loop block: animated. */
    public static function animatedGif(): string
    {
        return 'GIF89a'.pack('v', 2).pack('v', 2)."\xF0\x00\x00"
            ."\x00\x00\x00\xFF\xFF\xFF"
            ."\x21\xFF\x0BNETSCAPE2.0\x03\x01\x00\x00\x00"
            ."\x21\xF9\x04\x00\x0A\x00\x00\x00"
            ."\x2C\x00\x00\x00\x00\x02\x00\x02\x00\x00\x02\x02\x44\x01\x00"
            ."\x21\xF9\x04\x00\x0A\x00\x00\x00"
            ."\x2C\x00\x00\x00\x00\x02\x00\x02\x00\x00\x02\x02\x44\x01\x00"
            ."\x3B";
    }

    private static function gifHeader(int $width, int $height): string
    {
        // Packed byte 0xF0: global colour table present, 2 entries.
        return 'GIF89a'.pack('v', $width).pack('v', $height)."\xF0\x00\x00"
            ."\x00\x00\x00\xFF\xFF\xFF";
    }

    private static function gifSubBlocks(string $data): string
    {
        $out = '';

        foreach (str_split($data, 255) ?: [] as $part) {
            $out .= chr(strlen($part)).$part;
        }

        return $out."\x00";
    }

    /**
     * An application extension: an 11-byte identifier+auth code sub-block, optional data,
     * terminator.
     */
    private static function gifApplicationExtension(string $identifier11, string $data = ''): string
    {
        $body = chr(11).$identifier11;
        $body .= $data === '' ? '' : chr(strlen($data)).$data;

        return "\x21\xFF".$body."\x00";
    }

    private static function gifNetscapeLoop(int $loopCount = 0): string
    {
        return self::gifApplicationExtension('NETSCAPE2.0', "\x01".pack('v', $loopCount));
    }

    private static function gifComment(string $text): string
    {
        return "\x21\xFE".self::gifSubBlocks($text);
    }

    private static function gifGraphicControlExtension(int $delayCs = 10): string
    {
        return "\x21\xF9\x04\x00".pack('v', $delayCs)."\x00\x00";
    }

    private static function gifImageDescriptor(int $width, int $height, int $left = 0, int $top = 0): string
    {
        return "\x2C".pack('v', $left).pack('v', $top).pack('v', $width).pack('v', $height)."\x00"
            ."\x02".self::gifSubBlocks("\x44\x01");
    }

    private static function gifFrame(int $width, int $height, int $left = 0, int $top = 0): string
    {
        return self::gifGraphicControlExtension().self::gifImageDescriptor($width, $height, $left, $top);
    }

    /**
     * Every metadata shape `AnimatedImage` must drop, alongside the one it must keep: a
     * comment, two application extensions that are not the loop block (standing in for XMP and
     * an ICC profile), the NETSCAPE loop extension, two frames, and bytes after the trailer.
     */
    public static function gifWithEveryMetadataShape(): string
    {
        return self::gifHeader(4, 4)
            .self::gifComment('not part of the animation')
            .self::gifApplicationExtension('XMP DataXMP', "\x01\x02\x03")
            .self::gifApplicationExtension('ICCRGBG1012', "\x04\x05")
            .self::gifNetscapeLoop(0)
            .self::gifFrame(4, 4)
            .self::gifFrame(4, 4)
            ."\x3B"
            .'-- not part of the file --';
    }

    /**
     * What `gifWithEveryMetadataShape()` should become once `AnimatedImage` has walked it: the
     * header and screen, the loop extension it must keep, both frames, and a trailer -- the
     * comment, the two non-loop application extensions and the trailing garbage all gone.
     */
    public static function gifWithEveryMetadataShapeStripped(): string
    {
        return self::gifHeader(4, 4)
            .self::gifNetscapeLoop(0)
            .self::gifFrame(4, 4)
            .self::gifFrame(4, 4)
            ."\x3B";
    }

    /** Cut off mid-block: a structural defect, refused rather than decoded. */
    public static function truncatedGif(): string
    {
        $whole = self::gifHeader(4, 4).self::gifFrame(4, 4).self::gifFrame(4, 4)."\x3B";

        return substr($whole, 0, strlen($whole) - 6);
    }

    /** Ends cleanly right after a complete block, with no `0x3B` at all. */
    public static function gifWithoutTrailer(): string
    {
        return self::gifHeader(4, 4).self::gifFrame(4, 4).self::gifFrame(4, 4);
    }

    /** One image descriptor: stored, but `animated` stays false. */
    public static function oneFrameGif(): string
    {
        return self::gifHeader(4, 4).self::gifFrame(4, 4)."\x3B";
    }

    /** A logical screen over the 2048 px animated bound. */
    public static function oversizedGif(): string
    {
        return self::gifHeader(2049, 2049).self::gifFrame(4, 4)."\x3B";
    }

    /** A logical screen of 0x0: refused before a single block is read. */
    public static function zeroScreenGif(): string
    {
        return self::gifHeader(0, 0).self::gifFrame(0, 0)."\x3B";
    }

    /** A frame descriptor reaching past the logical screen: refused. */
    public static function gifFrameOutsideScreen(): string
    {
        return self::gifHeader(4, 4).self::gifFrame(4, 4, left: 2, top: 2)."\x3B";
    }

    /** The logical screen and the one frame differ, so the wire records the SCREEN. */
    public static function gifWithScreenLargerThanFrame(): string
    {
        return self::gifHeader(10, 8).self::gifFrame(4, 4)."\x3B";
    }

    private static function webpChunk(string $fourCc, string $payload): string
    {
        $chunk = $fourCc.pack('V', strlen($payload)).$payload;

        return strlen($payload) % 2 === 1 ? $chunk."\x00" : $chunk;
    }

    /** @param  array{icc?: bool, exif?: bool, xmp?: bool, anim?: bool}  $flags */
    private static function webpVp8x(int $width, int $height, array $flags = []): string
    {
        $bits = 0;
        $bits |= ($flags['icc'] ?? false) ? 0x20 : 0;
        $bits |= ($flags['exif'] ?? false) ? 0x08 : 0;
        $bits |= ($flags['xmp'] ?? false) ? 0x04 : 0;
        $bits |= ($flags['anim'] ?? true) ? 0x02 : 0;

        $payload = chr($bits)."\x00\x00\x00"
            .substr(pack('V', $width - 1), 0, 3)
            .substr(pack('V', $height - 1), 0, 3);

        return self::webpChunk('VP8X', $payload);
    }

    private static function webpAnim(int $loopCount = 0): string
    {
        return self::webpChunk('ANIM', "\x00\x00\x00\x00".pack('v', $loopCount));
    }

    /**
     * A frame at (0,0). The nested `VP8L` payload is never decoded by `AnimatedImage` -- it is
     * copied byte for byte -- so it need not be a genuine lossless bitstream, only correctly
     * framed as a chunk.
     */
    private static function webpAnmf(int $width, int $height, int $x = 0, int $y = 0): string
    {
        $header = substr(pack('V', intdiv($x, 2)), 0, 3)
            .substr(pack('V', intdiv($y, 2)), 0, 3)
            .substr(pack('V', $width - 1), 0, 3)
            .substr(pack('V', $height - 1), 0, 3)
            .substr(pack('V', 100), 0, 3) // duration, ms
            ."\x00"; // reserved + blend + dispose

        return self::webpChunk('ANMF', $header.self::webpChunk('VP8L', "\x2F".str_repeat("\x00", 8)));
    }

    public static function animatedWebp(int $width = 8, int $height = 8): string
    {
        $body = 'WEBP'.self::webpVp8x($width, $height)
            .self::webpAnim()
            .self::webpAnmf($width, $height)
            .self::webpAnmf($width, $height);

        return 'RIFF'.pack('V', strlen($body)).$body;
    }

    /** EXIF, `XMP ` and an ICC profile, all of which `AnimatedImage` drops. */
    public static function animatedWebpWithMetadata(int $width = 8, int $height = 8): string
    {
        $body = 'WEBP'.self::webpVp8x($width, $height, ['icc' => true, 'exif' => true, 'xmp' => true])
            .self::webpChunk('ICCP', str_repeat('I', 20))
            .self::webpAnim()
            .self::webpAnmf($width, $height)
            .self::webpAnmf($width, $height)
            .self::webpChunk('EXIF', str_repeat('E', 12))
            .self::webpChunk('XMP ', str_repeat('X', 9));

        return 'RIFF'.pack('V', strlen($body)).$body;
    }

    /** A frame rectangle that does not fit inside the declared canvas: refused. */
    public static function webpFrameOutsideCanvas(): string
    {
        $body = 'WEBP'.self::webpVp8x(10, 10)
            .self::webpAnim()
            .self::webpAnmf(20, 20)
            .self::webpAnmf(4, 4);

        return 'RIFF'.pack('V', strlen($body)).$body;
    }

    /**
     * A WebP with genuine alpha, RGBA-encoded: `imagewebp()` writes a lossy VP8X/ALPH/VP8 file
     * when the source carries a true alpha channel, the same shape a real transparent WebP
     * from a client would have.
     */
    public static function webpWithAlpha(int $width = 40, int $height = 30): string
    {
        $image = imagecreatetruecolor($width, $height);
        imagealphablending($image, false);
        imagesavealpha($image, true);
        imagefilledrectangle($image, 0, 0, $width, $height, imagecolorallocatealpha($image, 255, 0, 0, 0));
        imagefilledrectangle($image, 0, 0, intdiv($width, 2), $height, imagecolorallocatealpha($image, 0, 0, 0, 127));

        ob_start();
        imagewebp($image);

        return (string) ob_get_clean();
    }

    private static function pngChunk(string $type, string $data): string
    {
        return pack('N', strlen($data)).$type.$data.pack('N', crc32($type.$data));
    }

    /**
     * `png()` plus an `acTL` chunk right after `IHDR` -- enough to mark the file as an APNG
     * the way a real encoder would, while GD (which reads only the default image,
     * `IHDR`/`IDAT`/`IEND`, and skips the ancillary `acTL`/`fcTL`/`fdAT` chunks it does not
     * know) still decodes it as an ordinary still.
     */
    public static function apng(int $width = 40, int $height = 30): string
    {
        $png = self::png($width, $height);
        $ihdrEnd = 8 + 4 + 4 + 13 + 4; // signature + IHDR's length/type/data/crc
        $actl = self::pngChunk('acTL', pack('N', 2).pack('N', 0));

        return substr($png, 0, $ihdrEnd).$actl.substr($png, $ihdrEnd);
    }

    /** An ISO base media header whose brand makes libmagic say `video/mp4`. */
    public static function mp4Video(): string
    {
        return self::ftyp('isom', ['isom', 'mp41']);
    }

    /**
     * The same container with the `M4A ` brand: libmagic says `audio/x-m4a`, which the
     * pipeline folds to `audio/mp4`. This is what a device below API 29 records, because its
     * recorder gained Ogg only at 29.
     */
    public static function mp4Audio(): string
    {
        return self::ftyp('M4A ', ['M4A ', 'mp42', 'isom']);
    }

    /** A single Ogg page carrying an OpusHead packet: `audio/ogg`. */
    public static function oggOpus(): string
    {
        $head = 'OpusHead'."\x01\x01".pack('v', 312).pack('V', 48000).pack('v', 0)."\x00";

        return 'OggS'."\x00\x02".str_repeat("\x00", 8)
            .pack('V', 0x5CE1).pack('V', 0).pack('V', 0)
            ."\x01".chr(strlen($head)).$head;
    }

    public static function mp3(): string
    {
        return "ID3\x03\x00\x00\x00\x00\x00\x00".str_repeat("\xFF\xFB\x90\x00", 64);
    }

    public static function zip(): string
    {
        return "PK\x03\x04".str_repeat("\x00", 26).'skein'.str_repeat("\x00", 64);
    }

    public static function pdf(): string
    {
        return "%PDF-1.4\n1 0 obj\n<< /Type /Catalog >>\nendobj\ntrailer\n<< /Root 1 0 R >>\n%%EOF\n";
    }

    /** An ELF header. libmagic identifies it; GD would never be asked to. */
    public static function elf(): string
    {
        return "\x7FELF\x02\x01\x01\x00".str_repeat("\x00", 56);
    }

    /** Bytes libmagic cannot place at all: `application/octet-stream`. */
    public static function unidentifiable(int $length = 512): string
    {
        return "\x91\x37".random_bytes($length - 2);
    }

    /**
     * Sniffs as a JPEG -- the magic bytes are intact -- and does not decode. `getimagesize()`
     * refuses it before GD is ever handed it.
     * The filler is fixed: random bytes now and then hold a size marker, and then it
     * is refused for claiming to be enormous instead.
     */
    public static function truncatedJpeg(): string
    {
        return "\xFF\xD8\xFF\xE0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00".str_repeat("\x20", 400);
    }

    /**
     * An `UploadedFile` over a real temp file, in test mode so `isValid()` is true without a
     * genuine POST behind it.
     */
    public static function upload(string $bytes, string $name = 'blob', ?string $declaredMime = null): UploadedFile
    {
        return self::uploadFromPath(self::write($bytes), $name, $declaredMime);
    }

    /**
     * The same, at an EXACT total size, without ever holding that many bytes in a PHP string:
     * the cap tests need 10 MB and 26 MB files and the suite runs against a 128 MB limit.
     *
     * Padding is appended AFTER the format's own content. Every format used here tolerates
     * trailing bytes -- JPEG stops at EOI, ISO base media stops at the last box -- so a padded
     * fixture still sniffs and still decodes, which is what makes "exactly at the cap is
     * accepted" a real acceptance.
     */
    public static function uploadOfSize(string $bytes, int $size, string $name = 'blob'): UploadedFile
    {
        $path = self::write($bytes);
        $handle = fopen($path, 'ab');
        $remaining = $size - strlen($bytes);

        $chunk = str_repeat("\x00", 1024 * 1024);

        while ($remaining > 0) {
            $write = min($remaining, strlen($chunk));
            fwrite($handle, substr($chunk, 0, $write));
            $remaining -= $write;
        }

        fclose($handle);

        return self::uploadFromPath($path, $name);
    }

    public static function write(string $bytes): string
    {
        $path = tempnam(sys_get_temp_dir(), 'skeinfix');
        file_put_contents($path, $bytes);

        return $path;
    }

    private static function uploadFromPath(string $path, string $name, ?string $declaredMime = null): UploadedFile
    {
        // The fifth argument is `$test`. The third is the CLIENT-declared media type, which
        // every test that passes one is passing precisely to watch the server ignore it.
        return new UploadedFile($path, $name, $declaredMime, null, true);
    }

    private static function encode(int $width, int $height, string $encoder): string
    {
        $image = imagecreatetruecolor($width, $height);

        // Some real variation, so a JPEG of a photograph-sized canvas does not compress to a
        // few hundred bytes and make a size assertion meaningless.
        for ($x = 0; $x < $width; $x += 8) {
            imagefilledrectangle(
                $image,
                $x,
                0,
                $x + 4,
                $height,
                imagecolorallocate($image, ($x * 7) % 256, ($x * 13) % 256, ($x * 29) % 256),
            );
        }

        ob_start();
        $encoder($image);

        return (string) ob_get_clean();
    }

    /** @param  list<string>  $compatible */
    private static function ftyp(string $brand, array $compatible): string
    {
        $body = 'ftyp'.$brand.pack('N', 512).implode('', $compatible);

        return pack('N', strlen($body) + 4).$body.pack('N', 8).'free';
    }

    /**
     * The APP1/Exif segment: a little-endian TIFF holding IFD0, an Exif IFD and a GPS IFD,
     * laid out at fixed offsets computed from the entry counts.
     *
     * Values of four bytes or fewer live inline in the entry; longer ones live in the pool
     * after the last IFD and the entry carries an offset. Tags within an IFD are in ascending
     * order, which the format requires and some readers rely on.
     */
    private static function app1(int $orientation): string
    {
        $make = "Skein Optics\x00";
        $model = "SK-1 Test Camera\x00";
        $taken = "2021:07:04 11:22:33\x00";
        $serial = "SN-4471-EXIF\x00";

        // 40.689247 N, 74.044502 W expressed as degrees/minutes/seconds.
        $latitude = self::rationals([[40, 1], [41, 1], [2129, 100]]);
        $longitude = self::rationals([[74, 1], [2, 1], [4021, 100]]);

        $ifd0Offset = 8;
        $exifOffset = $ifd0Offset + self::ifdSize(5);
        $gpsOffset = $exifOffset + self::ifdSize(2);
        $pool = $gpsOffset + self::ifdSize(5);

        $data = '';
        $at = static function (string $value) use (&$data, $pool): int {
            $offset = $pool + strlen($data);
            $data .= $value;

            return $offset;
        };

        $makeAt = $at($make);
        $modelAt = $at($model);
        $takenAt = $at($taken);
        $serialAt = $at($serial);
        $latitudeAt = $at($latitude);
        $longitudeAt = $at($longitude);

        $ifd0 = self::ifd([
            [0x010F, 2, strlen($make), pack('V', $makeAt)],
            [0x0110, 2, strlen($model), pack('V', $modelAt)],
            [0x0112, 3, 1, pack('v', $orientation)."\x00\x00"],
            [0x8769, 4, 1, pack('V', $exifOffset)],
            [0x8825, 4, 1, pack('V', $gpsOffset)],
        ]);

        $exif = self::ifd([
            [0x9003, 2, strlen($taken), pack('V', $takenAt)],
            [0xA431, 2, strlen($serial), pack('V', $serialAt)],
        ]);

        $gps = self::ifd([
            [0x0000, 1, 4, "\x02\x03\x00\x00"],
            [0x0001, 2, 2, "N\x00\x00\x00"],
            [0x0002, 5, 3, pack('V', $latitudeAt)],
            [0x0003, 2, 2, "W\x00\x00\x00"],
            [0x0004, 5, 3, pack('V', $longitudeAt)],
        ]);

        $tiff = "II\x2A\x00".pack('V', $ifd0Offset).$ifd0.$exif.$gps.$data;
        $segment = "Exif\x00\x00".$tiff;

        // The length field counts itself but not the two marker bytes.
        return "\xFF\xE1".pack('n', strlen($segment) + 2).$segment;
    }

    private static function ifdSize(int $entries): int
    {
        return 2 + (12 * $entries) + 4;
    }

    /** @param  list<array{int, int, int, string}>  $entries */
    private static function ifd(array $entries): string
    {
        $out = pack('v', count($entries));

        foreach ($entries as [$tag, $type, $count, $value]) {
            $out .= pack('v', $tag).pack('v', $type).pack('V', $count).str_pad($value, 4, "\x00");
        }

        // No IFD follows this one.
        return $out.pack('V', 0);
    }

    /** @param  list<array{int, int}>  $pairs */
    private static function rationals(array $pairs): string
    {
        $out = '';

        foreach ($pairs as [$numerator, $denominator]) {
            $out .= pack('V', $numerator).pack('V', $denominator);
        }

        return $out;
    }
}
