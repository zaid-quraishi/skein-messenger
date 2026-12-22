<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Exceptions\ApiException;
use App\Http\Controllers\Controller;
use App\Support\LinkImage;
use Illuminate\Filesystem\FilesystemAdapter;
use Illuminate\Support\Facades\Storage;
use Symfony\Component\HttpFoundation\Response;

/**
 * `GET /link-images/{key}` -- the re-encoded picture behind a link preview card.
 *
 * One route and one method, beside `AvatarController::show()` and shaped like it, because it is
 * the same problem: small derived bytes, written once, behind an unguessable key, fetched by
 * every device that renders the row.
 */
class LinkImageController extends Controller
{
    /**
     * The route constraint, aliased so `routes/api.php` imports this controller and nothing
     * else -- `AvatarController::KEY_PATTERN`'s arrangement.
     */
    public const KEY_PATTERN = LinkImage::KEY_PATTERN;

    /**
     * `private`, for `AttachmentController`'s and `AvatarController`'s reason: content behind
     * an authenticated route must never enter a shared cache. `immutable` with no ETag is the
     * other half -- a key's bytes are written once and never rewritten, because a re-fetch
     * would be a new key, so "has this changed" has exactly one possible answer.
     */
    private const CACHE = 'private, max-age=31536000, immutable';

    public function show(string $key): Response
    {
        $disk = $this->disk();
        $storageKey = LinkImage::PATH.$key;

        if (! $disk->exists($storageKey)) {
            throw ApiException::notFound();
        }

        $headers = [
            /*
             * Detected from the stored bytes, as a thumbnail's and an avatar's are. The format
             * family survives the re-encode, and a `mime` column would be a second place for
             * that fact to drift from the file it describes.
             */
            'Content-Type' => $disk->mimeType($storageKey) ?: 'application/octet-stream',
            'Content-Disposition' => 'inline',
            'Cache-Control' => self::CACHE,
            // Load-bearing here in a way it is not for an avatar: these bytes began as a
            // stranger's file. The re-encode is what guarantees they are an image; this is
            // what guarantees no browser goes looking for a second opinion.
            'X-Content-Type-Options' => 'nosniff',
            'Vary' => 'Authorization',
        ];

        if ((bool) config('skein.media.accel')) {
            return response('', 200, $headers + [
                'X-Accel-Redirect' => ((string) config('skein.media.accel_path')).$storageKey,
            ]);
        }

        // No `Range` handling, for `AvatarController::show()`'s reason: this is a bounded
        // thumbnail-shaped image, not a 25 MB video, and no client issues a partial request
        // for one.
        return $disk->response($storageKey, null, $headers);
    }

    /**
     * Typed as the adapter rather than the contract because `mimeType()` is not on
     * `Contracts\Filesystem\Filesystem`.
     */
    private function disk(): FilesystemAdapter
    {
        return Storage::disk((string) config('skein.media.disk'));
    }
}
