<?php

declare(strict_types=1);

namespace App\Actions\Scheduling;

use Illuminate\Support\Facades\DB;

/** Cancel one parked message. */
final class CancelScheduledMessage
{
    public function handle(int $userId, int $conversationId, string $clientId): void
    {
        DB::update(<<<'SQL'
            UPDATE scheduled_messages
               SET canceled_at = now()
             WHERE sender_id = :me
               AND conversation_id = :cid
               AND client_id = CAST(:client AS uuid)
               AND canceled_at IS NULL
               AND promoted_at IS NULL
        SQL, ['me' => $userId, 'cid' => $conversationId, 'client' => $clientId]);
    }
}
