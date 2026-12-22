<?php

declare(strict_types=1);

namespace App\Actions\Users;

use Illuminate\Support\Facades\DB;

final class UnblockUser
{
    public function handle(int $blockerId, int $blockedId): void
    {
        DB::delete(
            'DELETE FROM blocks WHERE blocker_id = :me AND blocked_id = :target',
            ['me' => $blockerId, 'target' => $blockedId],
        );
    }
}
