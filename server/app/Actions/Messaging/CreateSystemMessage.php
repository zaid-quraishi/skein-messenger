<?php

declare(strict_types=1);

namespace App\Actions\Messaging;

use App\Events\MessageCreated;
use App\Events\ReadUpdated;
use App\Exceptions\ApiException;
use App\Support\Present;
use App\Support\Preview;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;

/**
 * Server-authored conversation events.
 *
 * A system message goes through the same locked `conversations` increment as a user send, so it
 * occupies a `seq` and participates in ordering and in delta sync exactly like a text message.
 * What it does not have is a `client_id` or a `sender_device_id` -- enforced by
 * `messages_system_is_unattributed` -- which places it outside the `(sender_id, client_id)`
 * dedupe rule entirely and means two system messages with no client id are never mistaken for
 * duplicates of each other.
 */
final class CreateSystemMessage
{
    /**
     * Step 1. Allocate `seq` and `rev` and refresh the chat-list row, holding exactly one
     * `conversations` row lock -- the same statement shape, and the same `FOR NO KEY UPDATE`, a
     * send takes.
     *
     * `$title` exists for the set-title operation, which is the one membership event that also
     * changes a column on this row. Passing it here rather than writing `conversations` a
     * second time keeps the row's lock count at one: `COALESCE(:title, c.title)` leaves the
     * title alone for every other kind.
     *
     * @return array{seq: int, rev: int}
     */
    public function allocate(int $conversationId, string $kind, ?string $title = null): array
    {
        $allocation = DB::selectOne(<<<'SQL'
            UPDATE conversations c
               SET last_seq               = c.last_seq + 1,
                   last_rev               = c.last_rev + 1,
                   last_message_at        = now(),
                   last_message_preview   = :preview,
                   last_message_sender_id = NULL,
                   updated_at             = now(),
                   title                  = COALESCE(:title, c.title)
             WHERE c.id = :cid
            RETURNING c.last_seq AS seq, c.last_rev AS rev
        SQL, [
            'preview' => Preview::systemMarker($kind),
            'title' => $title,
            'cid' => $conversationId,
        ]);

        if ($allocation === null) {
            throw ApiException::notFound();
        }

        return ['seq' => (int) $allocation->seq, 'rev' => (int) $allocation->rev];
    }

    /**
     * Step 3. Write the message at the allocated `(seq, rev)`, and advance the acting
     * participant's watermarks in the same atomic unit.
     *
     * `last_message_sender_id` was set to NULL by `allocate()` and this row's `sender_id` is
     * NULL to match, which is what makes the chat-list row render "Ravi added Asha" with no
     * sender prefix in front of it.
     *
     * @return array{message_id: int, seq: int, rev: int}
     */
    public function insert(int $conversationId, int $seq, int $rev, SystemEvent $event, bool $creditActor = true): array
    {
        $message = DB::selectOne(<<<'SQL'
            INSERT INTO messages
                (conversation_id, sender_id, sender_device_id, client_id,
                 seq, rev, type, body, created_at)
            VALUES
                (:cid, NULL, NULL, NULL, :seq, :rev, 'system', :body, now())
            RETURNING id, seq, rev
        SQL, [
            'cid' => $conversationId,
            'seq' => $seq,
            'rev' => $rev,
            'body' => $event->body(),
        ]);

        /*
         * Crediting the actor is what keeps a participant from accruing unread for their own
         * action. It is safe for every kind whose actor was ALREADY a member at a settled
         * watermark -- the advance moves them from `last_seq - 1` to `last_seq`, which is a
         * step of one.
         *
         * `member_joined` is the exception, and the reason is arithmetic rather than taste.
         */
        if ($creditActor && $event->actor !== null) {
            $credited = DB::selectOne(<<<'SQL'
                UPDATE participants
                   SET last_read_seq      = :seq,
                       last_read_at       = now(),
                       last_delivered_seq = GREATEST(last_delivered_seq, :seq2),
                       last_delivered_at  = now(),
                       updated_at         = now()
                 WHERE conversation_id = :cid
                   AND user_id = :actor
                   AND left_at IS NULL
                   AND last_read_seq < :seq3
                RETURNING last_read_seq, last_read_at
            SQL, [
                'seq' => $seq,
                'seq2' => $seq,
                'cid' => $conversationId,
                'actor' => $event->actor,
                'seq3' => $seq,
            ]);

            if ($credited !== null) {
                ReadUpdated::dispatch($conversationId, [$event->actor], [
                    'user_id' => $event->actor,
                    'seq' => (int) $credited->last_read_seq,
                    'at' => Present::stamp($credited->last_read_at),
                ]);
            }
        }

        /*
         * `ShouldDispatchAfterCommit`, so this fires on commit and never on a rollback -- with
         * no ordering code here and none in any caller. That is why the dispatch belongs in
         * `insert()` rather than after `handle()`'s transaction: a membership transaction that
         * rolls back after inserting (a guarded participants write returning zero rows on the
         * SECOND of two events, say) must broadcast nothing, and it gets that for free instead
         * of having to remember.
         */
        MessageCreated::dispatch((int) $message->id, $conversationId);

        return [
            'message_id' => (int) $message->id,
            'seq' => (int) $message->seq,
            'rev' => (int) $message->rev,
        ];
    }

    /**
     * The single-shot path: one event, one transaction, nothing between the allocation and the
     * insert.
     *
     * @return array{message_id: int, seq: int, rev: int}
     */
    public function handle(int $conversationId, SystemEvent $event): array
    {
        return DB::transaction(function () use ($conversationId, $event) {
            ['seq' => $seq, 'rev' => $rev] = $this->allocate($conversationId, $event->kind);

            return $this->insert($conversationId, $seq, $rev, $event);
        }, attempts: 1);
    }
}
