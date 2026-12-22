<?php

declare(strict_types=1);

namespace App\Actions\Messaging;

use App\Events\MessageDeleted;
use App\Exceptions\ApiException;
use App\Support\Present;
use App\Support\Preview;
use Illuminate\Support\Facades\DB;

/**
 * Deletion is a tombstone, never a row removal.
 *
 * The row keeps its `seq` forever, so every unread count computed as `last_seq - last_read_seq`
 * still counts it, every client's ordering is unchanged, and the delta-sync range scan still
 * returns it -- which is how a peer learns the deletion happened at all.
 * `messages_deleted_has_no_body` makes clearing the body a constraint rather than a habit.
 */
final class DeleteMessage
{
    /**
     * @return array{cid: int, d: array<string, mixed>}
     *
     * @throws ApiException 404, indistinguishable across every reason
     */
    public function handle(int $messageId, int $senderId): array
    {
        $target = DB::selectOne(
            'SELECT id, conversation_id, seq, rev, sender_id, type, deleted_at
               FROM messages WHERE id = :id',
            ['id' => $messageId],
        );

        if ($target === null || (int) $target->sender_id !== $senderId || $target->type === 'system') {
            throw ApiException::notFound();
        }

        if ($target->deleted_at !== null) {
            return ['cid' => (int) $target->conversation_id, 'd' => [
                'message_id' => (int) $target->id,
                'seq' => (int) $target->seq,
                'rev' => (int) $target->rev,
                'deleted_at' => Present::stamp($target->deleted_at),
            ]];
        }

        $result = $this->tombstone($target, $senderId);

        if ($result === null) {
            throw ApiException::notFound();
        }

        $payload = [
            'message_id' => (int) $result->id,
            'seq' => (int) $result->seq,
            'rev' => (int) $result->rev,
            'deleted_at' => Present::stamp($result->deleted_at),
        ];

        MessageDeleted::dispatch((int) $result->conversation_id, $payload);

        return ['cid' => (int) $result->conversation_id, 'd' => $payload];
    }

    /**
     * The sweeper's entry: the same tombstone transaction, with no sender to authorise -- the
     * server is acting on its own schedule. Answers null for a message already tombstoned or
     * gone, which is the sweep's no-op rather than anybody's error, and dispatches the same
     * `MessageDeleted` the manual path does: one deletion, one wire.
     *
     * @return array{cid: int, payload: array<string, mixed>}|null
     */
    public function expire(int $messageId): ?array
    {
        $target = DB::selectOne(
            'SELECT id, conversation_id, seq, rev, sender_id, type, deleted_at
               FROM messages WHERE id = :id',
            ['id' => $messageId],
        );

        if ($target === null || $target->type === 'system' || $target->deleted_at !== null) {
            return null;
        }

        try {
            $result = $this->tombstone($target, senderId: null);
        } catch (ApiException) {
            return null;
        }

        if ($result === null) {
            return null;
        }

        $payload = [
            'message_id' => (int) $result->id,
            'seq' => (int) $result->seq,
            'rev' => (int) $result->rev,
            'deleted_at' => Present::stamp($result->deleted_at),
        ];

        MessageDeleted::dispatch((int) $result->conversation_id, $payload);

        return ['cid' => (int) $result->conversation_id, 'payload' => $payload];
    }

    /**
     * The tombstone transaction -- the manual delete's and the expiry sweep's, one
     * implementation on purpose: every property the manual path earned (lock order, single
     * `rev`, preview handling, sidecars dying with the body) holds for a sweep because it IS
     * the manual path, with authorisation parameterised away. A null [$senderId] is the server
     * acting; a concrete one adds the `sender_id` conjunct to the guarded write, so a raced
     * re-check stays inside the statement that needs it.
     */
    private function tombstone(object $target, ?int $senderId): ?object
    {
        $senderConjunct = $senderId === null ? '' : 'AND sender_id = :me';

        return DB::transaction(function () use ($target, $senderId, $senderConjunct) {
            $allocation = DB::selectOne(<<<'SQL'
                UPDATE conversations c
                   SET last_rev = c.last_rev + 1,
                       last_message_preview =
                           CASE WHEN NOT EXISTS (SELECT 1 FROM messages m
                                                  WHERE m.conversation_id = c.id
                                                    AND m.seq > :seq)
                                THEN :preview
                                ELSE c.last_message_preview END,
                       updated_at = now()
                 WHERE c.id = :cid
                RETURNING c.last_rev AS rev
            SQL, [
                'seq' => $target->seq,
                'preview' => Preview::DELETED,
                'cid' => $target->conversation_id,
            ]);

            if ($allocation === null) {
                throw ApiException::notFound();
            }

            // No time window: a sender may delete their own message forever.
            $updated = DB::selectOne(<<<SQL
                UPDATE messages
                   SET body = NULL, deleted_at = now(), rev = :rev
                 WHERE id = :id
                   AND deleted_at IS NULL
                   AND type <> 'system'
                   {$senderConjunct}
                RETURNING id, conversation_id, seq, rev, deleted_at
            SQL, $senderId === null
                ? ['rev' => $allocation->rev, 'id' => $target->id]
                : ['rev' => $allocation->rev, 'id' => $target->id, 'me' => $senderId]);

            if ($updated === null) {
                throw ApiException::notFound();
            }

            /*
             * The reactions go with the body.
             *
             * One statement, and it is a HARD delete on a table whose rows are content. The
             * no-hard-delete rule is about message rows, and its reason is that removing one
             * punches a hole in `seq` that every client tolerates forever. A reaction row has
             * no `seq`, no ordering, no client that renders it as history, and nothing that
             * would notice a hole.
             */
            DB::delete('DELETE FROM reactions WHERE message_id = :id', ['id' => $target->id]);

            /* The link preview goes with the body too. */
            DB::delete('DELETE FROM link_previews WHERE message_id = :id', ['id' => $target->id]);

            /* The stars go with the body too. */
            DB::delete('DELETE FROM message_stars WHERE message_id = :id', ['id' => $target->id]);

            /*
             * The pin, last in the extended order `… -> message_stars -> message_pins`, and
             * removed here rather than merely un-serialised: a pin is a derived BAR pointing at
             * content, and a bar pointing at a tombstone is worse than no bar. Same
             * transaction, so the tombstone and the bar's disappearance commit together — no
             * window where a reader can jump to a deletion.
             */
            DB::delete('DELETE FROM message_pins WHERE message_id = :id', ['id' => $target->id]);

            DB::delete('DELETE FROM poll_votes WHERE message_id = :id', ['id' => $target->id]);
            DB::delete('DELETE FROM polls WHERE message_id = :id', ['id' => $target->id]);
            DB::delete('DELETE FROM message_mentions WHERE message_id = :id', ['id' => $target->id]);
            DB::delete('DELETE FROM message_contacts WHERE message_id = :id', ['id' => $target->id]);
            DB::delete('DELETE FROM message_locations WHERE message_id = :id', ['id' => $target->id]);
            DB::delete('DELETE FROM message_stickers WHERE message_id = :id', ['id' => $target->id]);
            DB::delete('DELETE FROM message_expiries WHERE message_id = :id', ['id' => $target->id]);

            return $updated;
        }, attempts: 1);
    }
}
