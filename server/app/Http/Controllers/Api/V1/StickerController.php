<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Exceptions\ApiException;
use App\Http\Controllers\Controller;
use Illuminate\Contracts\Filesystem\Filesystem;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Symfony\Component\HttpFoundation\Response;
use Symfony\Component\HttpFoundation\StreamedResponse;

/**
 * The sticker catalog: one GET for the listed packs, one GET for a sticker's bytes, one GET for
 * its thumbnail.
 *
 * Stickers are CATALOG, not content, and every route answers any authenticated user without a
 * participation gate: there is no conversation here to be a member of, nothing user-authored to
 * protect, and no existence oracle to avoid.
 */
class StickerController extends Controller
{
    private const CACHE = 'private, max-age=31536000, immutable';

    public function index(): Response
    {
        $packs = DB::select(<<<'SQL'
            SELECT p.id AS pack_id, p.key, p.title, p.attribution, p.license_url, p.license_text,
                   p.position AS pack_position,
                   s.id AS sticker_id, s.position, s.width, s.height, s.emoji, s.animated
              FROM sticker_packs p
              JOIN stickers s ON s.pack_id = p.id
             WHERE p.listed
             ORDER BY p.position, p.id, s.position, s.id
        SQL);

        $byPack = [];

        foreach ($packs as $row) {
            $packId = (int) $row->pack_id;
            $byPack[$packId] ??= [
                'id' => $packId,
                'key' => $row->key,
                'title' => $row->title,
                'attribution' => $row->attribution,
                'license_url' => $row->license_url,
                'license_text' => $row->license_text,
                'stickers' => [],
            ];
            $byPack[$packId]['stickers'][] = [
                'id' => (int) $row->sticker_id,
                'width' => (int) $row->width,
                'height' => (int) $row->height,
                'emoji' => $row->emoji,
                'animated' => (bool) $row->animated,
            ];
        }

        return response()->json(['packs' => array_values($byPack)]);
    }

    /**
     * The bytes. Immutable by construction — a seeded file is never rewritten, which is what
     * makes the year-long immutable cache honest. Any id works, listed or not: a retired
     * pack's stickers still render and forward.
     */
    public function file(string $id): Response
    {
        return $this->serveColumn($id, 'storage_key');
    }

    public function thumb(string $id): Response
    {
        return $this->serveColumn($id, 'thumb_key', fallbackColumn: 'storage_key');
    }

    private function serveColumn(string $id, string $column, ?string $fallbackColumn = null): Response
    {
        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        $row = DB::selectOne('SELECT storage_key, thumb_key, mime FROM stickers WHERE id = :id', ['id' => (int) $id]);

        if ($row === null) {
            throw ApiException::notFound();
        }

        $key = (string) ($row->{$column} ?? ($fallbackColumn !== null ? $row->{$fallbackColumn} : null));

        if ($key === '') {
            throw ApiException::notFound();
        }

        $disk = Storage::disk((string) config('skein.media.disk'));

        if (! $disk->exists($key)) {
            throw ApiException::notFound();
        }

        return $this->serve($disk, $key, (string) $row->mime);
    }

    /**
     * `X-Accel-Redirect` hands the bytes to nginx after PHP has authorised the request, the way
     * `AttachmentController::serve()` does: a Noto sticker is ~170 KB, and one sent to a
     * 500-member group is up to 500 first fetches, which is not worth holding a
     * `pm.max_children` worker for. `config('skein.media.accel')` selects the streaming
     * fallback for local development and the test suite, which have no nginx — sticker files
     * are small enough (the 500 KB cap) that no Range support is needed on that fallback,
     * unlike the attachment route's.
     */
    private function serve(Filesystem $disk, string $key, string $mime): Response
    {
        $headers = [
            'Content-Type' => $mime,
            'Cache-Control' => self::CACHE,
            'X-Content-Type-Options' => 'nosniff',
            'Vary' => 'Authorization',
        ];

        if ((bool) config('skein.media.accel')) {
            return response('', 200, $headers + [
                'X-Accel-Redirect' => ((string) config('skein.media.accel_path')).$key,
            ]);
        }

        return new StreamedResponse(function () use ($disk, $key): void {
            $stream = $disk->readStream($key);
            if ($stream !== false && $stream !== null) {
                fpassthru($stream);
                fclose($stream);
            }
        }, 200, $headers + [
            'Content-Length' => (string) $disk->size($key),
        ]);
    }
}
