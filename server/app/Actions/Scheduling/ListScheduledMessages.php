<?php

declare(strict_types=1);

namespace App\Actions\Scheduling;

use App\Support\Present;
use Illuminate\Support\Facades\DB;

/** The caller's own pending parks in one conversation. */
final class ListScheduledMessages
{
    /**
     * @return list<array{client_id: string, body: ?string, scheduled_at: ?string, parent_message_id: ?int}>
     */
    public function handle(int $userId, int $conversationId): array
    {
        $rows = DB::select(<<<'SQL'
            SELECT client_id, body, scheduled_at, parent_message_id
              FROM scheduled_messages
             WHERE sender_id = :me
               AND conversation_id = :cid
               AND canceled_at IS NULL
               AND promoted_at IS NULL
             ORDER BY scheduled_at, id
        SQL, ['me' => $userId, 'cid' => $conversationId]);

        return array_map(fn (object $row) => [
            'client_id' => (string) $row->client_id,
            'body' => $row->body === null ? null : (string) $row->body,
            'scheduled_at' => Present::stamp($row->scheduled_at),
            'parent_message_id' => $row->parent_message_id === null ? null : (int) $row->parent_message_id,
        ], $rows);
    }
}
