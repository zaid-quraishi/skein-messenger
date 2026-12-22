<?php

declare(strict_types=1);

namespace App\Actions\Messaging;

use App\Exceptions\ApiException;
use App\Support\Present;
use Illuminate\Support\Facades\DB;

/** Who has received, and who has read, one of your own messages. */
final class MessageReceipts
{
    /**
     * @return list<array{user_id: int, delivered: bool, read: bool, read_at: ?string}>
     *
     * @throws ApiException 404 for "not your message", "not a participant" and
     *                      "no such message" alike
     */
    public function handle(int $messageId, int $userId): array
    {
        $rows = DB::select(<<<'SQL'
            SELECT p.user_id,
                   p.last_delivered_seq >= m.seq AND disclosure.accepted        AS delivered,
                   p.last_read_seq >= m.seq
                       AND disclosure.accepted AND disclosure.receipts          AS "read",
                   CASE WHEN p.last_read_seq >= m.seq
                             AND disclosure.accepted AND disclosure.receipts
                        THEN p.last_read_at END                                 AS read_at
              FROM messages m
              JOIN conversations c ON c.id = m.conversation_id
              LEFT JOIN participants sp
                ON sp.conversation_id = m.conversation_id
               AND sp.user_id = m.sender_id
              LEFT JOIN participants p
                ON p.conversation_id = m.conversation_id
               AND p.left_at IS NULL
               AND p.user_id <> m.sender_id
              LEFT JOIN LATERAL (
                  SELECT c.type = 'group'
                         OR (sp.accepted_at IS NOT NULL
                             AND p.accepted_at IS NOT NULL)         AS accepted,
                         c.type = 'group'
                         OR (su.read_receipts AND pu.read_receipts) AS receipts
                    FROM users su, users pu
                   WHERE su.id = m.sender_id AND pu.id = p.user_id
              ) disclosure ON true
             WHERE m.id = :id
               AND m.sender_id = :me
             ORDER BY p.user_id
        SQL, ['id' => $messageId, 'me' => $userId]);

        if ($rows === []) {
            throw ApiException::notFound();
        }

        return array_values(array_map(fn (object $row): array => [
            'user_id' => (int) $row->user_id,
            'delivered' => (bool) $row->delivered,
            'read' => (bool) $row->read,
            'read_at' => Present::stamp($row->read_at),
        ], array_filter($rows, fn (object $row): bool => $row->user_id !== null)));
    }
}
