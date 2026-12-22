<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Attachments\CreateAttachment;
use App\Actions\Attachments\DeriveAttachment;
use App\Data\UploadAttachmentData;
use App\Exceptions\ApiException;
use App\Http\Controllers\Controller;
use Illuminate\Filesystem\FilesystemAdapter;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use RuntimeException;
use stdClass;
use Symfony\Component\HttpFoundation\Response;

class AttachmentController extends Controller
{
    /**
     * The bytes of a body a `206` may not exceed in one `echo`. 256 KiB keeps the output
     * buffer small on a 128 MB container while making the syscall count negligible against a
     * 25 MB video. It is only reached on the non-`accel` path -- in production nginx does the
     * byte pushing.
     */
    private const CHUNK = 262_144;

    /**
     * `private` is not negotiable: participant-gated content must never enter a shared cache.
     * `immutable` with NO ETag is the other half -- an attachment's bytes are written once and
     * never rewritten, so computing a hash per request would read 25 MB through SHA on a
     * 1.0-CPU container to answer a question with one possible answer. Eviction turning the URL
     * into a `410` later is not a cache-coherence problem: a client holding the bytes does not
     * need the server's opinion, and one that does not was going to make the request anyway.
     */
    private const CACHE = 'private, max-age=31536000, immutable';

    /**
     * POST /attachments -- multipart: one JSON `meta` part, a `file` part, and (for the visual
     * kinds) a `thumb` part.
     *
     * `201` on a first upload and `200` on a replay, with a BYTE-IDENTICAL body in both cases.
     * That is the send path's contract exactly, deliberately, so the client's "did this already
     * happen" is one rule everywhere and a client that ignores the status is still correct.
     */
    public function store(Request $request, CreateAttachment $create): JsonResponse
    {
        $result = $create->handle(new UploadAttachmentData(
            uploaderId: (int) $request->user()?->id,
            meta: $request->input('meta'),
            file: $request->file('file'),
            thumb: $request->file('thumb'),
        ));

        return response()->json(
            ['attachment' => $result['attachment']],
            $result['created'] ? 201 : 200,
        );
    }

    /**
     * POST /attachments/{id}/derive -- forwarding's only server-side seam.
     *
     * `201` with the ordinary attachment object, which is the upload's own response body built
     * by the same function: the forwarding client renders its pending bubble from this alone
     * and then issues an ordinary send naming the new id.
     */
    public function derive(Request $request, string $id, DeriveAttachment $derive): JsonResponse
    {
        return response()->json(
            ['attachment' => $derive->handle((int) $id, (int) $request->user()?->id)],
            201,
        );
    }

    /**
     * GET /attachments/{id} -- the original.
     *
     * Three lines, in an order that is the security property: authorise, then decide whether
     * there are bytes left, then emit headers.
     */
    public function show(Request $request, string $id): Response
    {
        $row = $this->gate((int) $request->user()?->id, $id);

        if ($row->storage_key === null) {
            throw ApiException::attachmentEvicted();
        }

        return $this->serve(
            $request,
            (string) $row->storage_key,
            (string) $row->mime,
            $row->kind === 'document',
            $row->filename,
        );
    }

    /** GET /attachments/{id}/thumb -- the ≤64 KB picture that outlives the original. */
    public function thumb(Request $request, string $id): Response
    {
        $row = $this->gate((int) $request->user()?->id, $id);

        if ($row->thumb_key === null) {
            throw ApiException::attachmentNotFound();
        }

        $key = (string) $row->thumb_key;

        /*
         * There is no `thumb_mime` column and there should not be one: the thumbnail preserves
         * ITS OWN format family through the re-encode (`ImageProcessor`), which is independent
         * of the original's -- a JPEG photograph may perfectly well carry a PNG thumbnail.
         * Detecting it from the stored bytes reads a few hundred of them; a column would be a
         * fourth place for the same fact to drift.
         */
        /*
         * NO filename, deliberately, even when the row records one. The thumbnail is a
         * different file -- a derived rendering the server made, in its own format family --
         * so naming it with the original's name would be a small lie told in a header, and
         * nothing saves a thumbnail under a name in the first place.
         */
        return $this->serve($request, $key, (string) $this->disk()->mimeType($key), false, null);
    }

    /**
     * The gate. One query, joining `attachments -> messages -> participants`, evaluated at
     * REQUEST time.
     *
     * A message row a device already holds confers no standing right to the bytes it describes:
     * a user removed from a group loses access to its media on the next request, which is the
     * rule `ConversationGate` already applies to the messages themselves. Nothing here is
     * cached, and nothing consults the state that held when the message was sent.
     */
    private function gate(int $userId, string $id): stdClass
    {
        $row = ctype_digit($id) && (int) $id > 0 ? DB::selectOne(<<<'SQL'
            SELECT a.kind, a.mime, a.filename, a.storage_key, a.thumb_key
              FROM attachments a
              LEFT JOIN messages m
                ON m.id = a.message_id
              LEFT JOIN participants p
                ON p.conversation_id = m.conversation_id
               AND p.user_id = :me
               AND p.left_at IS NULL
             WHERE a.id = :id
               AND CASE WHEN a.message_id IS NULL
                        THEN a.uploader_id = :uploader
                        ELSE m.deleted_at IS NULL AND p.user_id IS NOT NULL
                   END
        SQL, ['me' => $userId, 'uploader' => $userId, 'id' => (int) $id]) : null;

        if ($row === null) {
            throw ApiException::attachmentNotFound();
        }

        return $row;
    }

    private function serve(
        Request $request,
        string $key,
        string $mime,
        bool $asAttachment,
        ?string $filename,
    ): Response {
        $headers = [
            'Content-Type' => $mime,
            'Content-Disposition' => self::disposition($asAttachment, $filename),
            'Cache-Control' => self::CACHE,
            'X-Content-Type-Options' => 'nosniff',
            'Vary' => 'Authorization',
        ];

        if ((bool) config('skein.media.accel')) {
            return response('', 200, $headers + [
                'X-Accel-Redirect' => ((string) config('skein.media.accel_path')).$key,
            ]);
        }

        return $this->stream($request, $key, $headers);
    }

    /** The disposition type, plus the name when the row carries one. */
    private static function disposition(bool $asAttachment, ?string $filename): string
    {
        $type = $asAttachment ? 'attachment' : 'inline';

        if ($filename === null || $filename === '') {
            return $type;
        }

        return $type."; filename*=UTF-8''".rawurlencode($filename);
    }

    /**
     * The no-nginx path: `Range`, `If-Range`, `206` and `416` in PHP, over a handle opened
     * before the response exists.
     *
     * @param  array<string, string>  $headers
     */
    private function stream(Request $request, string $key, array $headers): Response
    {
        $handle = @fopen($this->disk()->path($key), 'rb');

        if ($handle === false) {
            /* A row claiming a key whose file is gone. */
            throw new RuntimeException('attachment file missing for a live storage key');
        }

        $stat = fstat($handle);
        $size = (int) $stat['size'];

        $headers['Accept-Ranges'] = 'bytes';
        // What `If-Range` actually validates against, there being no ETag.
        $headers['Last-Modified'] = gmdate('D, d M Y H:i:s \G\M\T', (int) $stat['mtime']);

        $ifRange = $request->header('If-Range');
        $range = $ifRange !== null && $ifRange !== $headers['Last-Modified']
            ? null
            : self::range($request->header('Range'), $size);

        if ($range === false) {
            fclose($handle);

            // No partial body, and a content range naming only the full length: the client
            // asked for bytes that do not exist.
            return response('', 416, ['Accept-Ranges' => 'bytes', 'Content-Range' => 'bytes */'.$size]);
        }

        [$start, $end] = $range ?? [0, $size - 1];
        $length = $end - $start + 1;

        $headers['Content-Length'] = (string) $length;

        if ($range !== null) {
            $headers['Content-Range'] = "bytes {$start}-{$end}/{$size}";
        }

        fseek($handle, $start);

        return response()->stream(function () use ($handle, $length) {
            $remaining = $length;

            while ($remaining > 0) {
                $chunk = fread($handle, (int) min(self::CHUNK, $remaining));

                if ($chunk === false || $chunk === '') {
                    break;
                }

                echo $chunk;
                $remaining -= strlen($chunk);
            }

            fclose($handle);
        }, $range === null ? 200 : 206, $headers);
    }

    /**
     * `null` to serve the whole representation, `false` for `416`, or the inclusive byte pair
     * to serve as a `206`.
     *
     * A request naming SEVERAL ranges is answered with the complete representation as a single
     * `200`: clients fall back correctly and a `multipart/byteranges` encoder earns nothing
     * here. A syntactically broken or backwards range is ignored the same way, which is what
     * RFC 9110 requires of an unsatisfiable-by-syntax range.
     *
     * @return array{int, int}|false|null
     */
    private static function range(?string $header, int $size): array|false|null
    {
        if ($header === null || ! str_starts_with($header, 'bytes=')) {
            return null;
        }

        $spec = substr($header, 6);

        if (str_contains($spec, ',') || preg_match('/^(\d*)-(\d*)$/', $spec, $m) !== 1) {
            return null;
        }

        [, $first, $last] = $m;

        if ($first === '') {
            // A suffix range: the LAST n bytes. `bytes=-` names no range at all and is
            // ignored; `bytes=-0` names an empty one and cannot be met.
            if ($last === '') {
                return null;
            }

            return (int) $last === 0 ? false : [max(0, $size - (int) $last), $size - 1];
        }

        $start = (int) $first;

        if ($start >= $size) {
            return false;
        }

        $end = $last === '' ? $size - 1 : min((int) $last, $size - 1);

        return $end < $start ? null : [$start, $end];
    }

    /**
     * The disk the media pipeline writes to, whatever config points at.
     *
     * Typed as the adapter rather than the contract because `mimeType()` is not on
     * `Contracts\Filesystem\Filesystem`, and detecting a thumbnail's format through the facade
     * is what keeps a later object-storage move a driver swap.
     */
    private function disk(): FilesystemAdapter
    {
        return Storage::disk((string) config('skein.media.disk'));
    }
}
