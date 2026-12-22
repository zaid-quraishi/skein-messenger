<?php

declare(strict_types=1);

namespace App\Actions\Messaging;

use App\Events\PollChanged;
use App\Exceptions\ApiException;
use App\Support\ErrorCode;
use App\Support\MessageSerialiser;
use Illuminate\Support\Facades\DB;

/**
 * A vote on a poll.
 *
 * Everything structural here is the react path: a classify outside the transaction that
 * authorises by participation, a no-op short-circuit that declines to allocate a `rev` for a
 * resubmitted end state, an allocation narrower than any other in the codebase, a guarded `rev`
 * bump on the message, and the sibling write last per the lock order.
 */
final class VotePoll
{
    /**
     * @param  list<int>  $options  the option indices the voter now holds; an
     *                              empty list retracts their vote entirely
     * @return array{message_id: int, rev: int, poll: array<string, mixed>}
     */
    public function handle(int $messageId, int $userId, array $options): array
    {
        /*
         * Step 0 -- classify. The JOIN on `participants` is the authorisation, and it comes
         * first for `ReactMessage`'s reason: without it the no-op short-circuit below would
         * answer a non-participant with the state of a poll they cannot see.
         *
         * `type`, `deleted_at` and `closed_at` are read here and REFUSE NOTHING. All three are
         * mutable, and the house rule is that a mutable condition is tested inside the
         * transaction under lock, in the guarded write. They are read so the short-circuit can
         * decline its fast path on a poll that is not votable.
         */
        $target = DB::selectOne(<<<'SQL'
            SELECT m.id, m.conversation_id, m.rev, m.type, m.deleted_at,
                   p.closed_at, p.multi, jsonb_array_length(p.options) AS option_count
              FROM messages m
              JOIN participants part ON part.conversation_id = m.conversation_id
                                    AND part.user_id = :me
                                    AND part.left_at IS NULL
              LEFT JOIN polls p ON p.message_id = m.id
             WHERE m.id = :id
        SQL, ['me' => $userId, 'id' => $messageId]);

        if ($target === null || $target->type !== 'poll' || $target->deleted_at !== null) {
            throw ApiException::notFound();
        }

        $wanted = $this->options(
            $options,
            $target->option_count === null ? 0 : (int) $target->option_count,
            (bool) $target->multi,
        );

        /*
         * Step 0.5 -- the no-op short-circuit, and it matters more here than it does for a
         * reaction. An at-least-once outbox makes replay the expected case, and a poll's
         * message row is larger than most: allocating a `rev` for a resubmitted identical vote
         * would redeliver the question, every option and every voter to every participant's
         * device, to record a change that did not happen.
         *
         * Declined -- deliberately -- when the poll is closed or tombstoned, so that a repeat
         * vote against a closed poll is refused rather than silently answered 200 from the fast
         * path. The refusal itself still happens under lock at step 2.
         */
        $held = $this->held($messageId, $userId);

        if ($held === $wanted && $target->deleted_at === null && $target->closed_at === null) {
            return $this->ack((int) $target->id, (int) $target->rev);
        }

        return DB::transaction(function () use ($target, $userId, $wanted) {
            /*
             * Step 1 -- allocate the `rev`, with `ReactMessage`'s deliberately narrow
             * statement and for its reasons: `last_rev` and `updated_at` and nothing else, so
             * "a vote MUST NOT touch the chat list" has no branch to get wrong, while the
             * delta cursor still moves.
             *
             * The EXISTS re-tests participation under lock -- participation is mutable, and a
             * member removed between the classify and here must be refused.
             */
            $allocation = DB::selectOne(<<<'SQL'
                UPDATE conversations c
                   SET last_rev   = c.last_rev + 1,
                       updated_at = now()
                 WHERE c.id = :cid
                   AND EXISTS (SELECT 1 FROM participants p
                                WHERE p.conversation_id = c.id
                                  AND p.user_id = :me
                                  AND p.left_at IS NULL)
                RETURNING c.last_rev AS rev
            SQL, ['cid' => $target->conversation_id, 'me' => $userId]);

            if ($allocation === null) {
                throw ApiException::notFound();
            }

            /*
             * Step 2 -- the guarded write, which is where every mutable refusal is decided.
             * Zero rows rolls step 1 back, so a refused vote consumes no `rev`.
             *
             * The closed test is a subquery on `polls` rather than a column on `messages`,
             * which is the price of keeping the poll's state off the hottest table -- and it
             * is the right price: the row is read under the same lock the bump takes.
             */
            $bumped = DB::selectOne(<<<'SQL'
                UPDATE messages m
                   SET rev = :rev
                 WHERE m.id = :mid
                   AND m.deleted_at IS NULL
                   AND m.type = 'poll'
                   AND EXISTS (SELECT 1 FROM polls p
                                WHERE p.message_id = m.id
                                  AND p.closed_at IS NULL)
                RETURNING m.id, m.rev
            SQL, ['rev' => $allocation->rev, 'mid' => $target->id]);

            if ($bumped === null) {
                $this->refuse((int) $target->id);
            }

            /*
             * Step 3 -- the sibling write, last, per the lock order.
             *
             * A delete-then-insert of exactly the voter's own rows, which is one statement pair
             * with no read between them and therefore no race with a concurrent vote by the
             * same user on another device. It is not a diff: recomputing which rows to add and
             * which to drop would be a read-then-write, and the set is at most twelve rows.
             */
            DB::delete('DELETE FROM poll_votes WHERE message_id = :mid AND user_id = :me', [
                'mid' => $target->id,
                'me' => $userId,
            ]);

            foreach ($wanted as $index) {
                DB::insert(
                    'INSERT INTO poll_votes (message_id, user_id, option_idx) VALUES (:mid, :me, :idx)',
                    ['mid' => $target->id, 'me' => $userId, 'idx' => $index],
                );
            }

            // afterCommit, so a rolled-back vote fans out nothing.
            PollChanged::dispatch((int) $target->id, (int) $target->conversation_id);

            return $this->ack((int) $bumped->id, (int) $bumped->rev);
        }, attempts: 1);
    }

    /**
     * The requested option set, normalised: de-duplicated, sorted, and bounded to the poll's
     * own option count.
     *
     * Sorting is not cosmetic. Two devices submitting `[1,0]` and `[0,1]` are submitting the
     * same vote, and the no-op short-circuit compares this list against the stored one -- so
     * without a canonical order, one of them would allocate a `rev` for a change that did not
     * happen.
     *
     * @param  list<int>  $options
     * @return list<int>
     */
    private function options(array $options, int $optionCount, bool $multi): array
    {
        foreach ($options as $option) {
            if (! is_int($option) && ! (is_string($option) && ctype_digit($option))) {
                throw ApiException::validation(['options' => ['invalid']]);
            }
        }

        $indices = array_values(array_unique(array_map('intval', $options)));
        sort($indices);

        if (! $multi && count($indices) > 1) {
            throw ApiException::validation(['options' => ['single_choice']]);
        }

        foreach ($indices as $index) {
            if ($index < 0 || $index >= $optionCount) {
                throw ApiException::validation(['options' => ['out_of_range']]);
            }
        }

        return $indices;
    }

    /**
     * The option indices this voter currently holds, in the same canonical order `options()`
     * produces, so the two are comparable with `===`.
     *
     * @return list<int>
     */
    private function held(int $messageId, int $userId): array
    {
        $rows = DB::select(
            'SELECT option_idx FROM poll_votes WHERE message_id = :mid AND user_id = :me ORDER BY option_idx',
            ['mid' => $messageId, 'me' => $userId],
        );

        return array_map(static fn (object $row) => (int) $row->option_idx, $rows);
    }

    /**
     * One 404 for "no such poll" and "not yours to see"; a 409 for a poll that is closed,
     * which is the one refusal a client can act on by re-rendering.
     *
     * Reached only from inside the transaction, so raising rolls the allocation back.
     */
    private function refuse(int $messageId): never
    {
        $state = DB::selectOne(<<<'SQL'
            SELECT m.deleted_at, p.closed_at
              FROM messages m
              LEFT JOIN polls p ON p.message_id = m.id
             WHERE m.id = :id
        SQL, ['id' => $messageId]);

        if ($state !== null && $state->deleted_at === null && $state->closed_at !== null) {
            throw ApiException::of(ErrorCode::PollClosed);
        }

        throw ApiException::notFound();
    }

    /** @return array{message_id: int, rev: int, poll: array<string, mixed>} */
    private function ack(int $messageId, int $rev): array
    {
        return [
            'message_id' => $messageId,
            'rev' => $rev,
            'poll' => MessageSerialiser::pollFor($messageId) ?? [],
        ];
    }
}
