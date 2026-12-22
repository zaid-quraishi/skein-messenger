<?php

declare(strict_types=1);

namespace App\Actions\Attachments;

use App\Data\UploadAttachmentData;
use App\Exceptions\ApiException;
use App\Models\Attachment;
use App\Support\AnimatedImage;
use App\Support\ImageProcessor;
use App\Support\MessageSerialiser;
use App\Support\Text;
use finfo;
use Illuminate\Contracts\Filesystem\Filesystem;
use Illuminate\Database\UniqueConstraintViolationException;
use Illuminate\Http\UploadedFile;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use RuntimeException;
use Throwable;

final class CreateAttachment
{
    /** @var list<string> */
    private const KINDS = ['image', 'video', 'document', 'voice'];

    /** @var list<string> */
    private const VISUAL = ['image', 'video'];

    /** @var list<string> */
    private const THUMB_FAMILIES = ['image/jpeg', 'image/webp'];

    /**
     * The two audio containers kind `voice` may take.
     *
     * @var list<string>
     */
    private const VOICE_CONTAINERS = ['audio/ogg', 'audio/mp4'];

    /**
     * libmagic spells some families more than one way depending on its version and on the
     * brand inside the container. Folding them here keeps the rest of the class -- and the
     * `mime` column, which the download route turns into a `Content-Type` -- speaking one name
     * per format.
     *
     * @var array<string, string>
     */
    private const ALIASES = [
        'audio/x-m4a' => 'audio/mp4',
        'audio/m4a' => 'audio/mp4',
        'audio/x-hx-aac-adts' => 'audio/aac',
        'audio/opus' => 'audio/ogg',
        'application/ogg' => 'audio/ogg',
        'video/x-m4v' => 'video/mp4',
        'image/x-ms-bmp' => 'image/bmp',
    ];

    /** @return array{created: bool, attachment: array<string, mixed>} */
    public function handle(UploadAttachmentData $data): array
    {
        $meta = self::meta($data->meta);                                    // 1

        $replay = self::find($data->uploaderId, $meta['upload_key']);       // 2

        if ($replay !== null) {
            return ['created' => false, 'attachment' => self::present($replay)];
        }

        $file = self::guardBody($data->file, $meta['kind']);                // 3
        $mime = self::sniff($file->getRealPath());                          // 4
        $kind = self::kind($mime, $meta['kind'], $meta['duration_ms']);     // 5

        $cap = (int) config("skein.media.caps.$kind");                      // 6

        if ((int) $file->getSize() > $cap) {
            throw ApiException::attachmentTooLarge($kind, $cap);
        }

        self::assertKindMeta($kind, $meta, $data->thumb);                   // 7

        $width = $height = $durationMs = null;
        $bytes = null;
        $size = (int) $file->getSize();
        $animated = false;

        if ($kind === 'image') {
            self::assertPixelBudget($file->getRealPath());                  // 8

            $isAnimatedContainer = $mime === 'image/gif'
                || ($mime === 'image/webp' && AnimatedImage::isAnimatedWebp($file->getRealPath()));

            if ($isAnimatedContainer) {
                $processed = self::processAnimated($file->getRealPath(), $mime); // 9
                $animated = $processed['frames'] >= 2;
            } else {
                /*
                 * The ternary IS the `original` feature, entire. Null is `reencode`'s
                 * documented "do not resize" -- the argument the thumbnail path at step 10
                 * already passes -- so original quality reuses that path rather than opening a
                 * new one. The decode, the `orient()` and the encode are outside the ternary
                 * and cannot be reached around: see the class docblock.
                 */
                $processed = self::process(                                 // 9
                    $file->getRealPath(),
                    $mime,
                    $meta['original'] ? null : (int) config('skein.media.image_max_edge'),
                    'file',
                );
            }

            $bytes = $processed['bytes'];
            $width = $processed['width'];
            $height = $processed['height'];
            $size = strlen($bytes);
        } elseif ($kind === 'video') {
            $width = $meta['width'];
            $height = $meta['height'];
            $durationMs = $meta['duration_ms'];
        } elseif ($kind === 'voice') {
            $durationMs = $meta['duration_ms'];
        }

        if ($meta['borderless']
            && ($kind !== 'image' || max((int) $width, (int) $height) > (int) config('skein.media.borderless_max_edge'))) {
            throw ApiException::validation(['borderless' => ['not_permitted']]);
        }

        $thumbBytes = $data->thumb === null ? null : self::thumbnail($data->thumb); // 10

        $blurhash = in_array($kind, self::VISUAL, true) ? (string) $meta['blurhash'] : null;

        if ($blurhash !== null) {
            self::assertBlurhash($blurhash);                                // 11
        }

        return self::store($data->uploaderId, $meta['upload_key'], [        // 12, 13
            'kind' => $kind,
            'mime' => $mime,
            'size' => $size,
            'width' => $width,
            'height' => $height,
            'duration_ms' => $durationMs,
            'blurhash' => $blurhash,
            'animated' => $animated,
            'borderless' => $meta['borderless'],
            // One column, no branch, no refusal. Sanitised at step 1 and null when there was
            // nothing usable to keep -- which is the same observable state as an upload that
            // named nothing, so a malformed name is not a state anyone downstream has to
            // model.
            'filename' => $meta['filename'],
        ], $file, $bytes, $thumbBytes);
    }

    /**
     * Step 1. The metadata part, decoded and type-checked.
     *
     * One JSON part rather than eight scalar form fields: the client already holds a
     * `@Serializable` descriptor for exactly this data, so the types survive the trip and
     * `duration_ms` arrives as an integer instead of as `"90000"` to be re-parsed.
     *
     * @return array{upload_key: string, kind: string, width: ?int, height: ?int, duration_ms: ?int, blurhash: mixed, original: bool, filename: ?string, borderless: bool}
     */
    private static function meta(mixed $raw): array
    {
        $meta = is_string($raw) ? json_decode($raw, true) : $raw;

        if (! is_array($meta)) {
            throw ApiException::validation(['meta' => ['invalid']]);
        }

        $key = $meta['upload_key'] ?? null;

        if ($key === null || $key === '') {
            throw ApiException::validation(['upload_key' => ['required']]);
        }

        if (! is_string($key) || ! Str::isUuid($key)) {
            throw ApiException::validation(['upload_key' => ['invalid']]);
        }

        $kind = $meta['kind'] ?? null;

        if (! in_array($kind, self::KINDS, true)) {
            throw ApiException::validation(['kind' => ['unsupported']]);
        }

        return [
            'upload_key' => $key,
            'kind' => $kind,
            'width' => self::dimension($meta['width'] ?? null, 'width'),
            'height' => self::dimension($meta['height'] ?? null, 'height'),
            'duration_ms' => self::duration($meta['duration_ms'] ?? null, $kind),
            'blurhash' => $meta['blurhash'] ?? null,
            'original' => self::flag($meta['original'] ?? null, 'original'),
            'filename' => Text::filename($meta['filename'] ?? null),
            'borderless' => self::flag($meta['borderless'] ?? null, 'borderless'),
        ];
    }

    /**
     * Absent is false, so the ordinary path is the compressed one and full quality is a
     * deliberate act.
     *
     * Read for every kind and ACTED ON only for `image`. Video, documents and voice notes are
     * already pass-through, so there is no downscale for the flag to skip; it is accepted and
     * ignored there rather than refused, because a client sending it on a document has made a
     * harmless mistake and a 422 would be a wire break for nothing.
     */
    private static function flag(mixed $value, string $field): bool
    {
        if ($value === null) {
            return false;
        }

        if (! is_bool($value)) {
            throw ApiException::validation([$field => ['invalid']]);
        }

        return $value;
    }

    /**
     * Positive, and inside `integer`'s range because that is the column's type: a value
     * Postgres would reject has to fail as a 422 here rather than as a 500 from the INSERT.
     */
    private static function dimension(mixed $value, string $field): ?int
    {
        if ($value === null) {
            return null;
        }

        if (! is_int($value) || $value < 1 || $value > 2_147_483_647) {
            throw ApiException::validation([$field => ['invalid']]);
        }

        return $value;
    }

    /**
     * The duration is required by the DECLARED kind, not the derived one, and that is
     * deliberate.
     */
    private static function duration(mixed $value, string $declaredKind): ?int
    {
        if ($value === null) {
            if ($declaredKind === 'voice') {
                throw ApiException::validation(['duration_ms' => ['required']]);
            }

            return null;
        }

        $duration = self::dimension($value, 'duration_ms');

        if ($declaredKind === 'voice' && $duration > (int) config('skein.media.voice_max_ms')) {
            throw ApiException::validation(['duration_ms' => ['too_long']]);
        }

        return $duration;
    }

    private static function find(int $uploaderId, string $uploadKey): ?Attachment
    {
        return Attachment::query()
            ->where('uploader_id', $uploaderId)
            ->where('upload_key', $uploadKey)
            ->first();
    }

    /**
     * Step 3. The two conditions no kind can rescue, checked before anything reads the file.
     *
     * The 413 names the DECLARED kind and that kind's own cap.
     */
    private static function guardBody(?UploadedFile $file, string $declaredKind): UploadedFile
    {
        if ($file === null) {
            throw ApiException::validation(['file' => ['required']]);
        }

        if (! $file->isValid()) {
            // PHP's own `upload_max_filesize`/`MAX_FILE_SIZE` overflow. "Too large" is the
            // honest answer; `invalid_request` would send the client looking for a defect in
            // bytes that are merely too big.
            if (in_array($file->getError(), [UPLOAD_ERR_INI_SIZE, UPLOAD_ERR_FORM_SIZE], true)) {
                throw ApiException::attachmentTooLarge($declaredKind, self::cap($declaredKind));
            }

            throw ApiException::validation(['file' => ['invalid']]);
        }

        $size = (int) $file->getSize();

        if ($size === 0) {
            throw ApiException::validation(['file' => ['empty']]);
        }

        if ($size > max(array_map('intval', (array) config('skein.media.caps')))) {
            throw ApiException::attachmentTooLarge($declaredKind, self::cap($declaredKind));
        }

        return $file;
    }

    private static function cap(string $kind): int
    {
        return (int) config("skein.media.caps.$kind");
    }

    /** Step 4. `finfo`, never `getClientMimeType()`. */
    private static function sniff(string $path): string
    {
        $mime = (new finfo(FILEINFO_MIME_TYPE))->file($path);

        if ($mime === false || $mime === '') {
            return 'application/octet-stream';
        }

        return self::ALIASES[$mime] ?? $mime;
    }

    /**
     * Step 5. Everything that is not one of the four recognised shapes is a document.
     *
     * `image/gif` is its own arm rather than a `ImageProcessor::isImage()` member: GIF is kind
     * `image` now that `AnimatedImage` can strip its metadata without re-encoding it, but
     * `ImageProcessor::FAMILIES` -- the allowlist three other callers (`UploadAvatar`,
     * `PostStory`, `UnfurlLink`) share -- does NOT change. Adding GIF there would let a GIF
     * avatar, story or link image through to `ImageProcessor::encoder()`, which has no GIF arm
     * and would silently write a JPEG under a recorded `image/gif`. An animated WebP was
     * already kind `image` by its type; nothing here changes for it.
     */
    private static function kind(string $mime, string $declaredKind, ?int $durationMs): string
    {
        return match (true) {
            $mime === 'image/gif', ImageProcessor::isImage($mime) => 'image',
            $mime === 'video/mp4' => 'video',
            in_array($mime, self::VOICE_CONTAINERS, true) && $declaredKind === 'voice' && $durationMs !== null => 'voice',
            default => 'document',
        };
    }

    /**
     * Step 7, keyed on the DERIVED kind.
     *
     * A document or a voice note supplying a thumbnail or a BlurHash is refused rather than
     * silently ignored: storing-then-ignoring is how a field ends up half-supported, and a
     * client sending one has a bug worth surfacing.
     *
     * @param  array{upload_key: string, kind: string, width: ?int, height: ?int, duration_ms: ?int, blurhash: mixed, original: bool, filename: ?string}  $meta
     */
    private static function assertKindMeta(string $kind, array $meta, ?UploadedFile $thumb): void
    {
        if (! in_array($kind, self::VISUAL, true)) {
            if ($thumb !== null) {
                throw ApiException::validation(['thumb' => ['not_permitted']]);
            }

            if ($meta['blurhash'] !== null) {
                throw ApiException::validation(['blurhash' => ['not_permitted']]);
            }

            return;
        }

        if ($thumb === null) {
            throw ApiException::validation(['thumb' => ['required']]);
        }

        if (! is_string($meta['blurhash']) || $meta['blurhash'] === '') {
            throw ApiException::validation(['blurhash' => ['required']]);
        }

        if ($kind !== 'video') {
            return;
        }

        $missing = [];

        foreach (['width', 'height', 'duration_ms'] as $field) {
            if ($meta[$field] === null) {
                $missing[$field] = ['required'];
            }
        }

        if ($missing !== []) {
            throw ApiException::validation($missing);
        }
    }

    /**
     * Step 8. The decompression-bomb guard.
     *
     * `getimagesize()` is core, reads the header only, costs no memory and never touches GD.
     * GD decompresses to `width x height x 4` regardless of file size, so a 3 MB 8000x6000
     * JPEG needs ~192 MB against a 128 MB limit and dies as a FATAL ERROR rather than an
     * exception: no envelope, no log line the triage tree knows, a bare 500. This is the check
     * that keeps step 9 from ever being asked.
     */
    private static function assertPixelBudget(string $path): void
    {
        $info = @getimagesize($path);

        if ($info === false) {
            throw ApiException::validation(['file' => ['undecodable']]);
        }

        if ((int) config('skein.media.max_pixels') < $info[0] * $info[1]) {
            throw ApiException::validation(['file' => ['too_many_pixels']]);
        }
    }

    /**
     * Step 10. The thumbnail: bounded, sniffed, decoded, and stripped by the same rule as an
     * original -- a thumbnail cropped from a photograph carries the same GPS tag the photograph
     * did.
     *
     * The pixel bound is a REFUSAL, not a scale. The byte bound alone permits a thumbnail that
     * is not a thumbnail, and the client that generates these is ours; scaling one down quietly
     * would hide the day it stopped generating them properly.
     */
    private static function thumbnail(UploadedFile $thumb): string
    {
        if (! $thumb->isValid() || (int) $thumb->getSize() === 0) {
            throw ApiException::validation(['thumb' => ['invalid']]);
        }

        if ((int) $thumb->getSize() > (int) config('skein.media.thumb_max_bytes')) {
            throw ApiException::validation(['thumb' => ['too_large']]);
        }

        $mime = self::sniff($thumb->getRealPath());

        if (! in_array($mime, self::THUMB_FAMILIES, true)) {
            throw ApiException::validation(['thumb' => ['unsupported']]);
        }

        $info = @getimagesize($thumb->getRealPath());

        if ($info === false) {
            throw ApiException::validation(['thumb' => ['undecodable']]);
        }

        if (max($info[0], $info[1]) > (int) config('skein.media.thumb_max_edge')) {
            throw ApiException::validation(['thumb' => ['too_large']]);
        }

        return self::process($thumb->getRealPath(), $mime, null, 'thumb')['bytes'];
    }

    /**
     * A decode or an encode that fails is PERMANENTLY invalid, not a server error: identical
     * bytes cannot start decoding later, so a retryable classification would make the client's
     * outbox retry forever. GD reports some of these as warnings rather than exceptions, which
     * Laravel's error handler turns into an `ErrorException`, so the catch is `Throwable`.
     *
     * @return array{bytes: string, width: int, height: int}
     */
    private static function process(string $path, string $mime, ?int $maxEdge, string $field): array
    {
        try {
            return ImageProcessor::reencode($path, $mime, $maxEdge);
        } catch (Throwable) {
            throw ApiException::validation([$field => ['undecodable']]);
        }
    }

    /**
     * `AnimatedImage`'s half of step 9: the same permanent-422 reasoning as `process()`, plus
     * the one bound a path that never decodes can apply -- a refusal on the longest edge, which
     * `original` does not lift because there is no scale here for that flag to suppress.
     *
     * @return array{bytes: string, width: int, height: int}
     */
    private static function processAnimated(string $path, string $mime): array
    {
        try {
            $result = AnimatedImage::strip($path, $mime);
        } catch (Throwable) {
            throw ApiException::validation(['file' => ['undecodable']]);
        }

        if (max($result['width'], $result['height']) > (int) config('skein.media.animated_max_edge')) {
            throw ApiException::validation(['file' => ['too_many_pixels']]);
        }

        return $result;
    }

    /**
     * Step 11. Base83, six characters at the shortest legal component count and at most
     * `blurhash_max` -- which is also `blurhash`'s column width, so a value that passes here
     * always fits. Over the bound is REFUSED; nothing is ever stored truncated, because a
     * truncated BlurHash decodes to something that is not the picture.
     *
     * The server never ENCODES one. Encoding means decoding the image to a pixel grid, which
     * is the exact GD work step 9 already does once, to reproduce a value the device computed
     * for free from a bitmap it already held.
     */
    private static function assertBlurhash(string $blurhash): void
    {
        $max = (int) config('skein.media.blurhash_max');

        if (preg_match('/^[0-9A-Za-z#$%*+,\-.:;=?@\[\]^_{|}~]{6,'.$max.'}$/', $blurhash) !== 1) {
            throw ApiException::validation(['blurhash' => ['invalid']]);
        }
    }

    /**
     * Steps 12 and 13, and the only place in this class that touches the disk.
     *
     * The shard is two hex characters of a fresh random UUID, not of the row id and not of the
     * client's `upload_key`: 256 directories filled evenly, and a storage path a client cannot
     * predict or address. The thumbnail is the sibling `.t` key, so one directory walk covers
     * both and the thumbnail stays addressable after `storage_key` is nulled by eviction --
     * which is the entire mechanism by which an evicted attachment keeps its picture.
     *
     * @param  array<string, mixed>  $row
     * @return array{created: bool, attachment: array<string, mixed>}
     */
    private static function store(
        int $uploaderId,
        string $uploadKey,
        array $row,
        UploadedFile $file,
        ?string $bytes,
        ?string $thumbBytes,
    ): array {
        $disk = Storage::disk((string) config('skein.media.disk'));

        $uuid = (string) Str::uuid();
        $storageKey = 'att/'.substr($uuid, 0, 2).'/'.$uuid;
        $thumbKey = $thumbBytes === null ? null : $storageKey.'.t';

        try {
            /*
             * An image is written from the re-encoded bytes already in memory. Everything else
             * is STREAMED from the temp file: a 25 MB video read into a string would be a
             * fifth of the container's memory limit for no purpose, and `putFileAs` is also
             * what makes the stored bytes byte-identical to the recorded ones.
             */
            $written = $bytes === null
                ? $disk->putFileAs(dirname($storageKey), $file, basename($storageKey))
                : $disk->put($storageKey, $bytes);

            if ($written === false) {
                throw new RuntimeException('attachment original could not be written');
            }

            if ($thumbKey !== null && $disk->put($thumbKey, (string) $thumbBytes) === false) {
                throw new RuntimeException('attachment thumbnail could not be written');
            }

            /*
             * The INSERT is wrapped so that a 23505 rolls back exactly one statement. Postgres
             * aborts the WHOLE transaction on a constraint violation -- every statement after
             * it fails with 25P02 -- so a bare INSERT inside any enclosing transaction would
             * leave the recovery below unable to issue the SELECT it needs. Standalone this is
             * one BEGIN/COMMIT around one row; nested it is a SAVEPOINT, which is the same
             * device `AttachmentSchemaTest` uses to survive its own deliberate violations.
             */
            $attachment = DB::transaction(fn () => Attachment::create([
                ...$row,
                'uploader_id' => $uploaderId,
                'upload_key' => $uploadKey,
                'storage_key' => $storageKey,
                'thumb_key' => $thumbKey,
            ]));

            return ['created' => true, 'attachment' => self::present($attachment)];
        } catch (UniqueConstraintViolationException $e) {
            self::discard($disk, $storageKey, $thumbKey);

            $winner = self::find($uploaderId, $uploadKey);

            if ($winner === null) {
                throw $e;
            }

            return ['created' => false, 'attachment' => self::present($winner)];
        } catch (Throwable $e) {
            self::discard($disk, $storageKey, $thumbKey);

            throw $e;
        }
    }

    private static function discard(Filesystem $disk, string $storageKey, ?string $thumbKey): void
    {
        $disk->delete(array_values(array_filter([$storageKey, $thumbKey])));
    }

    /**
     * The upload response body: every field the message wire object will later carry, so the
     * sender renders its own pending bubble from this alone and issues no further request
     * before dispatching its send.
     *
     * It IS the message wire object's attachment, not a copy of it -- built by the same
     * function, so the two cannot drift. No URL, no storage key and no path: the two endpoints
     * are derivable from `id`.
     *
     * @return array<string, mixed>
     */
    private static function present(Attachment $attachment): array
    {
        return MessageSerialiser::attachment($attachment);
    }
}
