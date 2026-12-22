<?php

declare(strict_types=1);

namespace App\Actions\Stories;

use App\Exceptions\ApiException;
use App\Support\BodyNormaliser;
use App\Support\ErrorCode;
use App\Support\ImageProcessor;
use App\Support\Present;
use finfo;
use Illuminate\Contracts\Filesystem\Filesystem;
use Illuminate\Http\UploadedFile;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Throwable;

/**
 * Post a story: an image with an optional caption, or a text story on a curated palette.
 *
 * The image half is the avatar pipeline's discipline on message-media's terms: sniffed MIME
 * (never the client's), `ImageProcessor::reencode` — orient, strip every metadata block, bound
 * the long edge, re-encode in family, and never upscale (this is content, not an avatar) —
 * stored under `stories/` on the media disk with the avatar's own two-level key shape. A story
 * image is the second-most-distributed picture a user produces; the EXIF strip is not optional
 * here either.
 */
final class PostStory
{
    public const PATH = 'stories/';

    private const MAX_EDGE = 1600;

    private const MAX_PALETTE = 11;

    /** The pixel-budget guard, the avatar's own: refuse decompression bombs before GD. */
    private const MAX_PIXELS = 50_000_000;

    /** @return array<string, mixed> the wire story, the snapshot's own shape */
    public function image(int $userId, ?UploadedFile $file, mixed $caption): array
    {
        if ($file === null || ! $file->isValid()) {
            throw ApiException::validation(['file' => ['required']]);
        }

        if ((int) $file->getSize() > (int) config('skein.stories.max_bytes')) {
            throw ApiException::validation(['file' => ['too_large']]);
        }

        $path = (string) $file->getRealPath();
        $mime = (string) (new finfo(FILEINFO_MIME_TYPE))->file($path);

        if (! ImageProcessor::isImage($mime)) {
            throw ApiException::validation(['file' => ['unsupported']]);
        }

        $dimensions = @getimagesize($path);

        if ($dimensions === false || ($dimensions[0] * $dimensions[1]) > self::MAX_PIXELS) {
            throw ApiException::validation(['file' => ['undecodable']]);
        }

        try {
            $processed = ImageProcessor::reencode($path, $mime, self::MAX_EDGE);
        } catch (Throwable) {
            // Permanently invalid: identical bytes cannot start decoding later.
            throw ApiException::validation(['file' => ['undecodable']]);
        }

        $body = BodyNormaliser::caption($caption);

        $uuid = (string) Str::uuid();
        $key = self::PATH.substr($uuid, 0, 2).'/'.$uuid;

        if (self::disk()->put($key, $processed['bytes']) === false) {
            throw new ApiException(ErrorCode::ServerError);
        }

        $row = DB::selectOne(<<<'SQL'
            INSERT INTO stories (user_id, kind, storage_key, mime, width, height, body, expires_at)
            VALUES (:uid, 'image', :key, :mime, :width, :height, :body, now() + interval '24 hours')
            RETURNING id, kind, width, height, body, palette, created_at, expires_at
        SQL, [
            'uid' => $userId,
            'key' => $key,
            'mime' => $mime,
            'width' => $processed['width'],
            'height' => $processed['height'],
            'body' => $body,
        ]);

        return self::wire($row);
    }

    /** @return array<string, mixed> */
    public function text(int $userId, mixed $body, mixed $palette): array
    {
        $normalised = BodyNormaliser::normalise($body);

        if (! is_int($palette) && ! (is_string($palette) && ctype_digit($palette))) {
            throw ApiException::validation(['palette' => ['required']]);
        }

        if ((int) $palette < 0 || (int) $palette > self::MAX_PALETTE) {
            throw ApiException::validation(['palette' => ['unknown']]);
        }

        $row = DB::selectOne(<<<'SQL'
            INSERT INTO stories (user_id, kind, body, palette, expires_at)
            VALUES (:uid, 'text', :body, :palette, now() + interval '24 hours')
            RETURNING id, kind, width, height, body, palette, created_at, expires_at
        SQL, [
            'uid' => $userId,
            'body' => $normalised,
            'palette' => (int) $palette,
        ]);

        return self::wire($row);
    }

    /** The one wire shape a story takes everywhere (the snapshot reuses it). */
    public static function wire(object $row, bool $viewed = false, ?int $viewCount = null): array
    {
        $story = [
            'id' => (int) $row->id,
            'kind' => (string) $row->kind,
            'created_at' => Present::stamp($row->created_at),
            'expires_at' => Present::stamp($row->expires_at),
        ];

        if ($row->kind === 'image') {
            $story['width'] = (int) $row->width;
            $story['height'] = (int) $row->height;
        }

        if ($row->body !== null) {
            $story['body'] = (string) $row->body;
        }

        if ($row->palette !== null) {
            $story['palette'] = (int) $row->palette;
        }

        $story['viewed'] = $viewed;

        if ($viewCount !== null) {
            $story['view_count'] = $viewCount;
        }

        return $story;
    }

    private static function disk(): Filesystem
    {
        return Storage::disk((string) config('skein.media.disk'));
    }
}
