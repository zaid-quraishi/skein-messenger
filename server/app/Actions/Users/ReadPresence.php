<?php

declare(strict_types=1);

namespace App\Actions\Users;

use App\Support\Presence;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;

/** Read one user's presence. */
final class ReadPresence
{
    /**
     * The state a target is present in, or the absence of one. Exactly one of three shapes,
     * and `last_seen_at` exists on exactly one of them.
     *
     * @return array{state: string, last_seen_at?: string}
     */
    public function handle(int $requesterId, int $targetId): array
    {
        $row = DB::selectOne(<<<'SQL'
            SELECT MAX(d.last_seen_at) AS seen
              FROM users t
              JOIN users me ON me.id = :me
              LEFT JOIN devices d ON d.user_id = t.id AND d.revoked_at IS NULL
             WHERE t.id = :target
               AND t.presence_visibility = 'everyone'
               AND me.presence_visibility = 'everyone'
               AND NOT EXISTS (
                   SELECT 1
                     FROM blocks b
                    WHERE (b.blocker_id = me.id AND b.blocked_id = t.id)
                       OR (b.blocker_id = t.id AND b.blocked_id = me.id)
               )
               AND EXISTS (
                   SELECT 1
                     FROM participants p1
                     JOIN participants p2 ON p2.conversation_id = p1.conversation_id
                    WHERE p1.user_id = me.id AND p1.left_at IS NULL
                                             AND p1.accepted_at IS NOT NULL
                      AND p2.user_id = t.id  AND p2.left_at IS NULL
                                             AND p2.accepted_at IS NOT NULL
               )
        SQL, ['me' => $requesterId, 'target' => $targetId]);

        $seen = $row?->seen;

        if ($seen === null) {
            return ['state' => 'unavailable'];
        }

        $at = CarbonImmutable::parse((string) $seen)->utc();

        if ($at->greaterThan(Presence::staleBefore())) {
            return ['state' => 'online'];
        }

        /*
         * FLOORED once, here, ON the WAY OUT -- so no consumer can forget, and so there is
         * exactly one place to look for the guarantee.
         *
         * This is a SECURITY property and not a formatting convenience. `TouchDeviceLastSeen`
         * refreshes the stored value on every authenticated request, throttled but unrounded,
         * so a raw instant is a sample of when the target's application last spoke to the
         * server. Polled once a minute, an uncoarsened value reconstructs a session log with
         * second-level precision -- which is a finer disclosure than "when they were last
         * around" and is not what a user consents to by leaving presence visible.
         */
        return [
            'state' => 'last_seen',
            'last_seen_at' => $at->startOfMinute()->toIso8601ZuluString('millisecond'),
        ];
    }
}
