<?php

declare(strict_types=1);

namespace App\Actions\Messaging;

use App\Events\MessageEdited;
use App\Exceptions\ApiException;
use App\Support\BodyNormaliser;
use App\Support\Mentions;
use App\Support\Present;
use App\Support\Preview;
use Illuminate\Support\Facades\DB;

/**
 * Editing allocates a `rev` -- an edit is a change to synchronise even though it is not a new
 * position in the display order, which is exactly why `rev` and `seq` are two counters rather
 * than one.
 *
 * Lock order is `conversations` then `messages`, per the invariant in `SendMessage`. That
 * forces the allocation to happen before the guarded message update, so a doomed edit wastes an
 * allocation and rolls it back. That is the deliberate trade: one wasted allocation in a rare
 * race, in exchange for a single mechanically checkable lock-ordering rule.
 */
final class EditMessage
{
    /**
     * @return array{cid: int, d: array<string, mixed>}
     *
     * @throws ApiException 404 for "not yours", "already deleted", "system",
     *                      "a voice message", "past the window" and "does not
     *                      exist" alike
     */
    public function handle(int $messageId, int $senderId, mixed $rawBody, mixed $rawAttachmentId = null): array
    {
        /*
         * Unlocked classify. It finds the conversation and the seq the allocation statement
         * needs, plus the type and bound kind the body rule and the preview need. The LEFT
         * JOIN is ordered so that a table which is 1:N-capable by schema and 1:1 by API cannot
         * make the answer depend on the planner.
         */
        $target = DB::selectOne(<<<'SQL'
            SELECT m.id, m.conversation_id, m.seq, m.sender_id, m.type, m.deleted_at,
                   a.id AS attachment_id, a.kind, a.animated, a.borderless
              FROM messages m
              LEFT JOIN attachments a ON a.message_id = m.id
             WHERE m.id = :id
             ORDER BY a.id
             LIMIT 1
        SQL, ['id' => $messageId]);

        if ($target === null
            || (int) $target->sender_id !== $senderId
            || $target->deleted_at !== null
            || in_array($target->type, ['system', 'voice', 'contact', 'location', 'sticker'], true)
            || (bool) $target->borderless) {
            throw ApiException::notFound();
        }

        // Only the sender reaches this, so a 422 discloses nothing. Naming the bound
        // attachment is a no-op and accepted; naming any other value -- including one on a
        // message that carries none -- is permanently invalid, because there is no operation
        // that replaces one attachment with another on an existing message.
        if ($rawAttachmentId !== null && $rawAttachmentId !== ''
            && (int) $rawAttachmentId !== (int) $target->attachment_id) {
            throw ApiException::validation(['attachment_id' => ['immutable']]);
        }

        // Validated by the rules of the message's own type: a media caption may be cleared, and
        // that is accepted rather than rejected as an empty body, because a media message may
        // be sent with no caption at all and the asymmetry would have nothing behind it.
        $body = $target->type === 'media'
            ? BodyNormaliser::caption($rawBody)
            : BodyNormaliser::normalise($rawBody);

        $marker = $target->kind === null ? null : ((bool) $target->animated ? 'gif' : (string) $target->kind);

        $preview = $marker === null
            ? Preview::of((string) $body)
            : Preview::forKind($marker, $body);

        $result = DB::transaction(function () use ($target, $senderId, $body, $preview) {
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
                'preview' => $preview,
                'cid' => $target->conversation_id,
            ]);

            if ($allocation === null) {
                throw ApiException::notFound();
            }

            $updated = DB::selectOne(<<<'SQL'
                UPDATE messages
                   SET body = :body, edited_at = now(), rev = :rev
                 WHERE id = :id
                   AND sender_id = :me
                   AND deleted_at IS NULL
                   AND type NOT IN ('system', 'voice', 'contact', 'location', 'sticker')
                   AND created_at > now() - make_interval(secs => :window)
                RETURNING id, conversation_id, seq, rev, edited_at
            SQL, [
                'body' => $body,
                'rev' => $allocation->rev,
                'id' => $target->id,
                'me' => $senderId,
                'window' => (int) config('skein.edit_window'),
            ]);

            if ($updated === null) {
                // Rolls the whole transaction back, returning the allocation.
                throw ApiException::notFound();
            }

            /*
             * Re-resolution. The body changed, so the mention set must be allowed to change
             * with it — a delete-and-insert against the CURRENT participants, inside the
             * transaction that wrote the body, so the two can never disagree.
             *
             * What re-resolution must NOT do is notify: an edit is not a new arrival. That
             * holds structurally rather than by care — the push decision lives in
             * `FanOutMessage`, which only `MessageCreated` dispatches, and an edit dispatches
             * `MessageEdited`. There is no code path from here to a wake.
             */
            if ($target->type === 'text') {
                DB::delete('DELETE FROM message_mentions WHERE message_id = :mid', ['mid' => $updated->id]);

                foreach (Mentions::resolve((int) $updated->conversation_id, Mentions::candidates($body)) as $userId) {
                    DB::insert(
                        'INSERT INTO message_mentions (message_id, user_id) VALUES (:mid, :uid)',
                        ['mid' => $updated->id, 'uid' => $userId],
                    );
                }
            }

            return $updated;
        }, attempts: 1);

        $payload = [
            'message_id' => (int) $result->id,
            'seq' => (int) $result->seq,
            'rev' => (int) $result->rev,
            'body' => $body,
            'edited_at' => Present::stamp($result->edited_at),
        ];

        MessageEdited::dispatch((int) $result->conversation_id, $payload);

        return ['cid' => (int) $result->conversation_id, 'd' => $payload];
    }
}
