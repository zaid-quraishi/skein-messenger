<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Users\UploadAvatar;
use App\Exceptions\ApiException;
use App\Http\Controllers\Controller;
use App\Models\User;
use App\Support\Present;
use Illuminate\Filesystem\FilesystemAdapter;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\Storage;
use Symfony\Component\HttpFoundation\Response;

/**
 * The user's own avatar: set it, clear it, fetch it.
 *
 * Three routes and no id anywhere. `POST /me/avatar` and `DELETE /me/avatar` name their subject
 * the way `PUT /devices/me/push-token` and `PATCH /me/profile` already do, which is what makes
 * "a user may set only their own avatar" structural: there is no route on which another user's
 * id could be written, so the rule needs no check that could be forgotten.
 */
class AvatarController extends Controller
{
    /**
     * The route constraint for `GET /avatars/{key}`.
     *
     * Declared here as an alias so `routes/api.php` needs no import beyond this controller,
     * and defined in the action so the pattern the router enforces and the pattern the storage
     * layout produces cannot drift apart.
     */
    public const KEY_PATTERN = UploadAvatar::KEY_PATTERN;

    /**
     * `private` is not negotiable: an avatar is participant-visible content behind an
     * authenticated route and must never enter a shared cache. `immutable` with no ETag is the
     * other half -- a key's bytes are written once and never rewritten, because a replacement
     * is a new key, so there is exactly one possible answer to "has this changed".
     * `AttachmentController` carries the same value for the same two reasons.
     */
    private const CACHE = 'private, max-age=31536000, immutable';

    /**
     * POST /me/avatar -- multipart, one `file` part.
     *
     * Answers with the presented user rather than with a bare URL, matching `PATCH
     * /me/profile`: the caller has just changed a field of its own profile and renders the
     * result, and a second request for it would race the change it just made.
     */
    public function store(Request $request, UploadAvatar $action): JsonResponse
    {
        /** @var User $user */
        $user = $request->user();

        return response()->json(['user' => Present::user($action->handle($user, $request->file('file')))]);
    }

    /** DELETE /me/avatar -- back to the monogram, not to a stored default image. */
    public function destroy(Request $request, UploadAvatar $action): JsonResponse
    {
        /** @var User $user */
        $user = $request->user();

        return response()->json(['user' => Present::user($action->clear($user))]);
    }

    /**
     * GET /avatars/{key} -- the bytes.
     *
     * Authenticated, like every other route in its group, so possessing the reference is not by
     * itself sufficient to fetch the image. It is NOT participant-scoped, and that is the
     * deliberate difference from `AttachmentController::show()`: an avatar is shown to everyone
     * who can see the subject at all -- in a chat list, a member list, a search result, a
     * system message -- so a per-conversation gate would have to be a per-request union of
     * every conversation the pair share, to protect a photograph its owner published to all of
     * them. Unguessability carries that half.
     */
    public function show(string $key): Response
    {
        $disk = $this->disk();
        $storageKey = UploadAvatar::PATH.$key;

        if (! $disk->exists($storageKey)) {
            throw ApiException::notFound();
        }

        $headers = [
            /*
             * Detected from the stored bytes, exactly as a thumbnail's is. The format family
             * survives the re-encode -- a PNG avatar stays a PNG -- and a `mime` column would
             * be a second place for that fact to drift from the file it describes.
             */
            'Content-Type' => $disk->mimeType($storageKey) ?: 'application/octet-stream',
            'Content-Disposition' => 'inline',
            'Cache-Control' => self::CACHE,
            'X-Content-Type-Options' => 'nosniff',
            'Vary' => 'Authorization',
        ];

        if ((bool) config('skein.media.accel')) {
            return response('', 200, $headers + [
                'X-Accel-Redirect' => ((string) config('skein.media.accel_path')).$storageKey,
            ]);
        }

        return $disk->response($storageKey, null, $headers);
    }

    /**
     * Typed as the adapter rather than the contract because `mimeType()` is not on
     * `Contracts\Filesystem\Filesystem` -- the same reason `AttachmentController` types it
     * this way.
     */
    private function disk(): FilesystemAdapter
    {
        return Storage::disk((string) config('skein.media.disk'));
    }
}
