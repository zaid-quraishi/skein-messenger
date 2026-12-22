<?php

declare(strict_types=1);

namespace App\Support;

/**
 * The audience predicate, written once.
 *
 * Visible-to(viewer, poster) ≡ a live DM exists between them AND no block in either direction.
 */
final class StoryAudience
{
    /**
     * The fragment. [$posterExpr] is a CODE-CONTROLLED SQL expression (a column such as
     * `s.user_id`, never request input). The viewer binds three numbered sibling parameters
     * `:{$viewerPrefix}1..3` — the codebase's standing convention, because pgsql's native
     * prepares refuse one name bound twice.
     */
    public static function visible(string $viewerPrefix, string $posterExpr): string
    {
        return <<<SQL
            (
                EXISTS (
                    SELECT 1
                      FROM conversations dm
                      JOIN participants pv ON pv.conversation_id = dm.id
                                          AND pv.user_id = :{$viewerPrefix}1 AND pv.left_at IS NULL
                                          AND pv.accepted_at IS NOT NULL
                      JOIN participants pp ON pp.conversation_id = dm.id
                                          AND pp.user_id = {$posterExpr} AND pp.left_at IS NULL
                                          AND pp.accepted_at IS NOT NULL
                     WHERE dm.type = 'dm'
                )
                AND NOT EXISTS (
                    SELECT 1 FROM blocks b
                     WHERE (b.blocker_id = :{$viewerPrefix}2 AND b.blocked_id = {$posterExpr})
                        OR (b.blocker_id = {$posterExpr} AND b.blocked_id = :{$viewerPrefix}3)
                )
            )
        SQL;
    }
}
