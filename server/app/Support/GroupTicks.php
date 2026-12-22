<?php

declare(strict_types=1);

namespace App\Support;

use App\Actions\Watermarks\Participants;
use App\Events\TicksUpdated;
use Illuminate\Support\Facades\DB;

/** The group tick aggregate, and the rule that decides when it goes on the wire. */
final class GroupTicks
{
    /**
     * The aggregate over the other current participants, to be prefixed onto an advance
     * statement. Bound with `:cid_o` / `:uid_o` -- named parameters are distinct from the
     * statement's own because PDO with emulation off binds each name exactly once.
     */
    public const OTHERS_CTE = <<<'SQL'
        WITH others AS (
            SELECT min(last_read_seq)      AS r,
                   min(last_delivered_seq) AS d
              FROM participants
             WHERE conversation_id = :cid_o AND left_at IS NULL AND user_id <> :uid_o
        )
        SQL;

    /**
     * The four columns the advance statements add to their `RETURNING`. Requires `others` in
     * the `FROM` list alongside the existing `participants old` self-join; `others` is an
     * ungrouped aggregate, so it is exactly one row and the cross join cannot multiply the
     * update's result.
     *
     * Both watermarks are computed even where only one can have moved: the frame carries BOTH
     * integers, so `AdvanceDelivered` still needs the current read MIN to fill it, and reading
     * it from the same statement is free.
     */
    public const RETURNING = <<<'SQL'
        LEAST(others.r, old.last_read_seq)      AS min_read_before,
        LEAST(others.r, p.last_read_seq)        AS min_read_after,
        LEAST(others.d, old.last_delivered_seq) AS min_delivered_before,
        LEAST(others.d, p.last_delivered_seq)   AS min_delivered_after
        SQL;

    /**
     * The aggregate over EVERY current participant.
     *
     * For the membership call site, which has no single row whose before and after can be read
     * from one statement. Zero current participants yields zero rather than NULL -- the last
     * member leaving takes the MIN nowhere, and there is nobody left to broadcast to anyway.
     *
     * @return array{read: int, delivered: int}
     */
    public static function mins(int $conversationId): array
    {
        $row = DB::selectOne(<<<'SQL'
            SELECT COALESCE(min(last_read_seq), 0)      AS r,
                   COALESCE(min(last_delivered_seq), 0) AS d
              FROM participants
             WHERE conversation_id = :cid AND left_at IS NULL
        SQL, ['cid' => $conversationId]);

        return ['read' => (int) $row->r, 'delivered' => (int) $row->d];
    }

    /**
     * Membership call site: pass what {@see mins()} returned BEFORE the guarded participants
     * write, and this re-reads the after side and decides.
     *
     * @param  array{read: int, delivered: int}  $before
     */
    public static function broadcastIfMovedSince(int $conversationId, array $before): bool
    {
        $after = self::mins($conversationId);

        return self::broadcastIfMoved(
            $conversationId,
            readBefore: $before['read'],
            deliveredBefore: $before['delivered'],
            readAfter: $after['read'],
            deliveredAfter: $after['delivered'],
        );
    }

    /**
     * Broadcast `ticks.update` iff either aggregate STRICTLY INCREASED.
     *
     * Strictly, and only upwards. A decrease is never broadcast. No watermark moves backwards,
     * so the one way the MIN can fall is membership: a newly added member joins at watermark 0
     * and drops the true MIN. The conversation delta carries the live aggregate and corrects
     * it; a frame would only race with it. The frame is an ADVANCE HINT, the delta is
     * authoritative -- a client must not treat the frame as the whole truth nor clamp its local
     * value monotonically.
     */
    public static function broadcastIfMoved(
        int $conversationId,
        int $readBefore,
        int $deliveredBefore,
        int $readAfter,
        int $deliveredAfter,
    ): bool {
        if ($readAfter <= $readBefore && $deliveredAfter <= $deliveredBefore) {
            return false;
        }

        $userIds = Participants::of($conversationId);

        if ($userIds === []) {
            return false;
        }

        TicksUpdated::dispatch($conversationId, $userIds, [
            'read_seq' => $readAfter,
            'delivered_seq' => $deliveredAfter,
        ]);

        return true;
    }
}
