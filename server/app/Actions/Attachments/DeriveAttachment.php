<?php

declare(strict_types=1);

namespace App\Actions\Attachments;

use App\Exceptions\ApiException;
use App\Support\MessageSerialiser;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

final class DeriveAttachment
{
    private const DERIVE = <<<'SQL'
        INSERT INTO attachments
               (message_id, uploader_id, upload_key, kind, storage_key, thumb_key,
                mime, size, width, height, duration_ms, blurhash, animated, borderless, created_at)
        SELECT  NULL, :me, CAST(:key AS uuid), a.kind, a.storage_key, a.thumb_key,
                a.mime, a.size, a.width, a.height, a.duration_ms, a.blurhash,
                a.animated, a.borderless, now()
          FROM  attachments a
          JOIN  messages m      ON m.id = a.message_id
          JOIN  participants p  ON p.conversation_id = m.conversation_id
                               AND p.user_id = :participant AND p.left_at IS NULL
         WHERE  a.id = :src
           AND  a.storage_key IS NOT NULL
           AND  m.deleted_at IS NULL
        RETURNING id, kind, mime, size, width, height, duration_ms, blurhash, animated, borderless, evicted_at
    SQL;

    /**
     * The failure path's ONE unlocked probe: the same statement's joins with the liveness test
     * removed. If the source is readable by this caller and merely reclaimed, the derive is
     * refused as gone; anything else is the indistinguishable not-found.
     *
     * Dropping exactly one condition is what keeps `410` from becoming an existence oracle. A
     * probe that tested `evicted_at` alone would tell a stranger that an id they cannot read
     * exists and has been reclaimed -- which is the disclosure the download route's own gate
     * is shaped to prevent, in the same two steps and the same order.
     */
    private const PROBE = <<<'SQL'
        SELECT 1
          FROM  attachments a
          JOIN  messages m      ON m.id = a.message_id
          JOIN  participants p  ON p.conversation_id = m.conversation_id
                               AND p.user_id = :participant AND p.left_at IS NULL
         WHERE  a.id = :src
           AND  m.deleted_at IS NULL
    SQL;

    /**
     * The derived attachment, in the upload response's own shape -- built by
     * `MessageSerialiser::attachment()` rather than beside it, so a forward's pending bubble
     * is laid out from exactly the fields an upload's is.
     *
     * @return array<string, mixed>
     */
    public function handle(int $sourceId, int $userId): array
    {
        $derived = DB::selectOne(self::DERIVE, [
            'me' => $userId,
            'participant' => $userId,
            'key' => (string) Str::uuid(),
            'src' => $sourceId,
        ]);

        if ($derived === null) {
            $this->refuse($sourceId, $userId);
        }

        return MessageSerialiser::attachment($derived);
    }

    /**
     * Classified exactly as `refuseBinding()` classifies, and with the same two `ErrorCode`
     * cases it already uses: `attachment_not_found` and `attachment_evicted` mean precisely
     * these two things, so no new case is added.
     */
    private function refuse(int $sourceId, int $userId): never
    {
        $readable = DB::selectOne(self::PROBE, ['participant' => $userId, 'src' => $sourceId]);

        throw $readable === null
            ? ApiException::attachmentNotFound()
            : ApiException::attachmentEvicted();
    }
}
