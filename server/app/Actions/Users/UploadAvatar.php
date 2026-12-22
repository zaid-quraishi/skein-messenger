<?php

declare(strict_types=1);

namespace App\Actions\Users;

use App\Exceptions\ApiException;
use App\Models\User;
use App\Support\ErrorCode;
use App\Support\ImageProcessor;
use finfo;
use Illuminate\Contracts\Filesystem\Filesystem;
use Illuminate\Http\UploadedFile;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Throwable;

/**
 * The avatar pipeline, for a user and for a group.
 *
 * `CreateAttachment` is neither called nor modified. Sharing its code would make an avatar an
 * `attachments` row, which drags in `upload_key` dedupe, `message_id`, the binding rules, the
 * orphan sweep, the 24-hour unbound expiry and the storage budget -- every one of which is
 * wrong for an avatar, and each of which would then need an "unless it is an avatar" branch in
 * a class whose 13 numbered steps are its documentation. What is worth sharing is the ORDER,
 * because the order is the part that carries the security property, and the processor, because
 * the re-encode is the metadata strip.
 */
final class UploadAvatar
{
    /**
     * The storage prefix. `att/`'s sibling, and deliberately not a subdirectory of it -- an
     * avatar is not an attachment, and the eviction sweep's own `allFiles('att')` is what
     * makes that separation load-bearing rather than cosmetic.
     */
    public const PATH = 'avatars/';

    /** `{ab}/{uuid}`, lowercase hex. */
    public const KEY_PATTERN = '[0-9a-f]{2}/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}';

    /** `POST /me/avatar`. Steps 1-6, returning the user as the client should now render it. */
    public function handle(User $user, ?UploadedFile $file): User
    {
        return $this->set($user, $this->store($file));
    }

    /**
     * `DELETE /me/avatar`. Null the column, commit, then unlink -- the same order and for the
     * same reason a replacement uses.
     *
     * Clearing returns the user to the monogram fallback, never to a stored default image.
     * There is no default avatar file, no route that serves one and no reference that names
     * one; `avatar_url IS NULL` is the whole representation of "no avatar", which is what
     * makes the client's monogram the only placeholder in the product rather than one of two.
     */
    public function clear(User $user): User
    {
        return $this->set($user, null);
    }

    /**
     * Steps 1-5 and the file write: everything up to but not including the row.
     *
     * @return string the absolute URL now naming the stored bytes
     */
    public function store(?UploadedFile $file): string
    {
        $file = self::guardBody($file);                                     // 1
        $mime = self::sniff($file->getRealPath());                          // 2

        if (! ImageProcessor::isImage($mime)) {                             // 3
            throw ApiException::validation(['file' => ['unsupported']]);
        }

        self::assertPixelBudget($file->getRealPath());                      // 4

        try {                                                               // 5
            $processed = ImageProcessor::square(
                $file->getRealPath(),
                $mime,
                (int) config('skein.avatar.edge'),
            );
        } catch (Throwable) {
            // Permanently invalid, not a server error: identical bytes cannot start decoding
            // later, so a retryable classification would make a client retry them for ever. GD
            // reports some of these as warnings, which Laravel's handler turns into an
            // `ErrorException` -- hence `Throwable` rather than `Exception`.
            throw ApiException::validation(['file' => ['undecodable']]);
        }

        $uuid = (string) Str::uuid();
        $key = substr($uuid, 0, 2).'/'.$uuid;

        self::disk()->put(self::PATH.$key, $processed['bytes']);            // 6

        return self::url($key);
    }

    /**
     * The absolute URL of `GET /avatars/{key}`.
     *
     * Rooted on `config('app.url')` rather than on the request, because the value is STORED: a
     * reference minted against whichever host happened to serve the upload would follow the
     * row into every delta and every client that renders it. The path comes from the named
     * route rather than from a literal, so the `/api/v1` prefix is not copied out of
     * `bootstrap/app.php` into a second place that could drift from it.
     */
    public static function url(string $key): string
    {
        return rtrim((string) config('app.url'), '/').route('avatars.show', ['key' => $key], absolute: false);
    }

    /**
     * The one write, and the unlink that follows it.
     *
     * The self-join returns the value the UPDATE DISPLACED -- Postgres evaluates the `FROM`
     * alias against the pre-update snapshot -- so the file that is removed is exactly the one
     * this statement unreferenced, rather than the one the request happened to read when it
     * started. Under two devices racing, the read-then-update spelling never deletes live bytes
     * either, but it leaks the loser's file; this one does not.
     */
    private function set(User $user, ?string $url): User
    {
        $row = DB::selectOne(<<<'SQL'
            UPDATE users u
               SET avatar_url = :url, updated_at = now()
              FROM users old
             WHERE u.id = :id AND old.id = u.id AND u.deleted_at IS NULL
            RETURNING old.avatar_url AS previous
        SQL, ['url' => $url, 'id' => $user->id]);

        if ($row === null) {
            // The file THIS request just stored -- `clear()` passes $url = null and there is
            // nothing to unlink on that path.
            if ($url !== null) {
                self::unlink($url);
            }

            throw ApiException::of(ErrorCode::Unauthenticated);
        }

        self::unlink($row->previous);

        return $user->refresh();
    }

    /**
     * Deletes the file a stored avatar URL names, if -- and only if -- this class minted it
     * (`storageKeyOf()`'s guard). `set()` uses this for a replacement's or a clear's old file;
     * `DeleteAccount` uses it after commit for the URL its own transaction just nulled, which
     * is the same "this class's own reference or nothing" rule applied from a second call site
     * rather than duplicated at it.
     */
    public static function unlink(mixed $url): void
    {
        $key = self::storageKeyOf($url);

        if ($key !== null) {
            self::disk()->delete($key);
        }
    }

    /**
     * The storage key a stored reference names, or null if this class did not mint it.
     *
     * The candidate is round-tripped through `url()` and compared for equality, so the only
     * strings that resolve to a path are ones this class produced. A URL set by any other
     * means -- a group avatar pointed at a CDN through `PUT /conversations/{id}/avatar`, which
     * takes an arbitrary absolute URL -- resolves to null and is never unlinked.
     */
    private static function storageKeyOf(mixed $url): ?string
    {
        if (! is_string($url) || preg_match('#/('.self::KEY_PATTERN.')$#', $url, $match) !== 1) {
            return null;
        }

        return self::url($match[1]) === $url ? self::PATH.$match[1] : null;
    }

    /**
     * Step 1. The three conditions no later step can rescue, checked before anything reads the
     * file.
     */
    private static function guardBody(?UploadedFile $file): UploadedFile
    {
        if ($file === null) {
            throw ApiException::validation(['file' => ['required']]);
        }

        if (! $file->isValid()) {
            // PHP's own `upload_max_filesize`/`MAX_FILE_SIZE` overflow reaches here with no
            // readable body. "Too large" is the honest answer for those two; anything else is
            // a broken upload.
            throw ApiException::validation(['file' => [
                in_array($file->getError(), [UPLOAD_ERR_INI_SIZE, UPLOAD_ERR_FORM_SIZE], true) ? 'too_large' : 'invalid',
            ]]);
        }

        $size = (int) $file->getSize();

        if ($size === 0) {
            throw ApiException::validation(['file' => ['empty']]);
        }

        if ($size > (int) config('skein.avatar.max_bytes')) {
            throw ApiException::validation(['file' => ['too_large']]);
        }

        return $file;
    }

    /** Step 2. `finfo`, never `getClientMimeType()`. See the class docblock. */
    private static function sniff(string $path): string
    {
        $mime = (new finfo(FILEINFO_MIME_TYPE))->file($path);

        return $mime === false || $mime === '' ? 'application/octet-stream' : $mime;
    }

    /**
     * Step 4. The decompression-bomb guard, sharing `media.max_pixels` with the message path
     * rather than declaring a second bound: the hazard is GD's `width x height x 4` against
     * the container's memory limit, which is the same number whatever the image is destined to
     * become.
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
     * The same disk the media pipeline writes to. Avatars share the volume and the driver --
     * so an object-storage move stays one driver swap -- and share neither the prefix nor the
     * budget.
     */
    private static function disk(): Filesystem
    {
        return Storage::disk((string) config('skein.media.disk'));
    }
}
