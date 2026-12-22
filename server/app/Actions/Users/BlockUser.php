<?php

declare(strict_types=1);

namespace App\Actions\Users;

use Illuminate\Support\Facades\DB;

/**
 * Set a block.
 *
 * This action and {@see UnblockUser} express the two ends of a state a user chose. Neither
 * reads the current row to decide what to do with it.
 */
final class BlockUser
{
    public function handle(int $blockerId, int $blockedId): void
    {
        DB::statement(<<<'SQL'
            INSERT INTO blocks (blocker_id, blocked_id)
            SELECT :me, u.id
              FROM users u
             WHERE u.id = :target
               AND u.id <> :me2
               AND u.username IS NOT NULL
            ON CONFLICT DO NOTHING
        SQL, ['me' => $blockerId, 'target' => $blockedId, 'me2' => $blockerId]);
    }
}
