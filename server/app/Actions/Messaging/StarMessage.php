<?php

declare(strict_types=1);

namespace App\Actions\Messaging;

use App\Exceptions\ApiException;
use Illuminate\Support\Facades\DB;

/** Star and unstar: two statements, no transaction, and nothing written to the message. */
final class StarMessage
{
    /**
     * Set the mark. `204` on success, one indistinguishable `404` otherwise.
     *
     * `DeriveAttachment`'s construction, and `SearchMessages`' claim one level down: the
     * `participants` join is the access check. There is no `ConversationGate` call, no `if`,
     * and no filter that could be written without it -- delete the join and `p.left_at` becomes
     * unresolvable, so the query fails to compile rather than quietly starring anything.
     *
     * @throws ApiException 404 not_found -- for no such message, for a
     *                      conversation the caller is not in, and for a tombstone
     */
    public function star(int $messageId, int $userId): void
    {
        $visible = DB::selectOne(<<<'SQL'
            WITH visible AS (
                SELECT m.id
                  FROM messages m
                  JOIN participants p ON p.conversation_id = m.conversation_id
                                     AND p.user_id = CAST(:me AS bigint)
                                     AND p.left_at IS NULL
                 WHERE m.id = CAST(:id AS bigint)
                   AND m.deleted_at IS NULL
            ), starred AS (
                INSERT INTO message_stars (message_id, user_id)
                SELECT v.id, CAST(:me2 AS bigint) FROM visible v
                ON CONFLICT (message_id, user_id) DO NOTHING
            )
            SELECT id FROM visible
        SQL, ['me' => $userId, 'id' => $messageId, 'me2' => $userId]);

        if ($visible === null) {
            throw ApiException::notFound();
        }
    }

    /**
     * Clear the mark. Always `204`; there is no failure mode.
     *
     * The caller asked for an end state and holds it afterwards, so unstarring twice,
     * unstarring something never starred, and unstarring a message id that names nothing are
     * one success -- the same shape `DELETE /conversations/{id}/scheduled/{clientId}` and
     * `DELETE /blocks/{userId}` already answer with, and the reason there is no branch here to
     * get wrong.
     */
    public function unstar(int $messageId, int $userId): void
    {
        DB::delete(
            'DELETE FROM message_stars WHERE message_id = :id AND user_id = :me',
            ['id' => $messageId, 'me' => $userId],
        );
    }
}
