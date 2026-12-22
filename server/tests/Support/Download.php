<?php

declare(strict_types=1);

namespace Tests\Support;

use App\Models\Attachment;
use Illuminate\Contracts\Filesystem\Filesystem;
use Illuminate\Support\Facades\Storage;
use Illuminate\Testing\TestResponse;

/** The download half of the media tests, in one autoloaded place. */
final class Download
{
    /**
     * `get()` rather than `getJson()`: a successful download is bytes, not JSON, and an
     * `Accept: application/json` on it would be a lie the test tells the endpoint. Every
     * failure still renders the house envelope regardless -- `bootstrap/app.php` keys that on
     * `api/*`, not on the Accept header.
     *
     * @param  array<string, string>  $headers
     */
    public static function original(string $token, int|string $id, array $headers = []): TestResponse
    {
        return test()->withToken($token)->withHeaders($headers)->get("/api/v1/attachments/{$id}");
    }

    /** @param  array<string, string>  $headers */
    public static function thumb(string $token, int|string $id, array $headers = []): TestResponse
    {
        return test()->withToken($token)->withHeaders($headers)->get("/api/v1/attachments/{$id}/thumb");
    }

    /**
     * Puts real bytes behind a factory row's two keys.
     *
     * The factory writes the columns and nothing else -- it is a database fixture -- so
     * anything asserting on a served body has to place the files itself. A genuine JPEG for
     * the thumbnail rather than a text blob, because the thumb route derives its
     * `Content-Type` by detecting the stored bytes and a plausible one is what makes that
     * assertion mean something.
     */
    public static function place(Attachment $attachment, ?string $original = null, ?string $thumb = null): void
    {
        $disk = self::disk();

        if ($attachment->storage_key !== null) {
            $disk->put($attachment->storage_key, $original ?? 'original bytes');
        }

        if ($attachment->thumb_key !== null) {
            $disk->put($attachment->thumb_key, $thumb ?? self::jpeg());
        }
    }

    /**
     * Writes a file of exactly `$size` bytes carrying `pattern()`, a megabyte at a time, so a
     * 20 MB fixture never exists as a 20 MB PHP string in a suite that runs against a 128 MB
     * limit.
     */
    public static function fill(string $key, int $size): void
    {
        $disk = self::disk();
        $disk->put($key, '');

        $handle = fopen($disk->path($key), 'wb');

        for ($written = 0; $written < $size; $written += 1024 * 1024) {
            fwrite($handle, self::pattern($written, (int) min(1024 * 1024, $size - $written)));
        }

        fclose($handle);
    }

    /**
     * Byte `n` of a filled file is `chr(n % 251)`.
     *
     * A prime cycle that does not divide any power of two means no two windows of the same
     * length are equal unless they start at the same offset, so a range assertion catches an
     * off-by-one at either end -- which a file of repeated blocks, or of one repeated
     * character, would not.
     */
    public static function pattern(int $offset, int $length): string
    {
        static $cycle = null;

        if ($cycle === null) {
            $cycle = implode('', array_map(chr(...), range(0, 250)));
        }

        $skip = $offset % 251;

        return substr(str_repeat($cycle, intdiv($skip + $length, 251) + 1), $skip, $length);
    }

    /** The disk the media pipeline writes to, whatever config points at. */
    public static function disk(): Filesystem
    {
        return Storage::disk((string) config('skein.media.disk'));
    }

    /** A tiny real JPEG, so `finfo` reports `image/jpeg` for a placed thumbnail. */
    private static function jpeg(): string
    {
        $image = imagecreatetruecolor(8, 8);

        ob_start();
        imagejpeg($image);

        return (string) ob_get_clean();
    }
}
