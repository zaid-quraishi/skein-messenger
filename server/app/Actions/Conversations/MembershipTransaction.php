<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Actions\Messaging\CreateSystemMessage;
use App\Exceptions\ApiException;
use App\Exceptions\MembershipUnchanged;
use App\Support\ConversationGate;
use App\Support\ErrorCode;
use App\Support\EventLog;
use App\Support\GroupTicks;
use App\Support\Preview;
use App\Support\SystemEvent;
use Closure;
use Illuminate\Support\Facades\DB;

/**
 * The membership transaction. One shape, six operations.
 *
 * Add, remove, leave, set-role, set-title and set-avatar are the same three steps in the same
 * order, differing only in one guarded statement:
 *
 * 1. `conversations` allocate `seq` + `rev`, refresh the preview marker, and
 *
 *                       ONE row lock, `FOR NO KEY UPDATE`, exactly as a send.
 */
final class MembershipTransaction
{
    /** The participant cap, counting only members whose membership has not ended. */
    public const CAP = 500;

    public function __construct(private readonly CreateSystemMessage $messages) {}

    /**
     * One membership operation: one transaction, one or more events.
     *
     * @param  list<int>  $targetUserIds
     */
    public function run(Closure $operation, array $targetUserIds = [], string $targetField = 'username'): void
    {
        try {
            DB::transaction(function () use ($operation, $targetUserIds, $targetField) {
                if ($targetUserIds !== []) {
                    $this->assertTargetsLive($targetUserIds, $targetField);
                }

                return $operation($this);
            }, attempts: 1);
        } catch (MembershipUnchanged) {
            /*
             * A deliberate rollback, not a failure. The requester was entitled to act and
             * there was nothing to do, so the operation succeeds having written nothing: no
             * participant row touched, no system message, and -- because step 1's increment
             * rolled back with everything else -- no `seq` and no `rev` consumed.
             */
        }
    }

    /**
     * @param  list<int>  $targetUserIds
     *
     * @throws ApiException
     */
    private function assertTargetsLive(array $targetUserIds, string $targetField): void
    {
        $ids = array_values(array_unique(array_map(intval(...), $targetUserIds)));

        $live = DB::select(
            'SELECT id FROM users WHERE id = ANY(CAST(:ids AS bigint[])) AND deleted_at IS NULL ORDER BY id FOR SHARE',
            ['ids' => '{'.implode(',', $ids).'}'],
        );

        if (count($live) !== count($ids)) {
            throw ApiException::validation([$targetField => ['unknown']]);
        }
    }

    /**
     * One event: allocate, guarded write, system message.
     *
     * @param  string  $kind  one of `SystemEvent::KINDS`; drives the preview marker
     * @param  int|null  $actor  the user whose entitlement step 2 re-derives, or
     *                           null when the server acted (succession)
     * @param  Closure(int, int): int  $write  step 2, receiving `(seq, rev)` and
     *                                         returning the rows it affected
     * @param  Closure(): SystemEvent  $event  step 3's body, built only once the
     *                                         write is known to have happened
     * @param  bool  $creditActor  whether the actor's watermarks advance to this
     *                             event (see `CreateSystemMessage::insert`; only
     *                             the invite join declines it)
     * @param  array<string, string|null>  $set  at most one of `title` /
     *                                           `avatar_url` / `description` /
     *                                           `members_can_send` /
     *                                           `members_can_edit_info` to write
     *                                           on the conversation row in step 1
     *
     * @throws ApiException|MembershipUnchanged
     */
    public function event(
        int $conversationId,
        string $kind,
        ?int $actor,
        Closure $write,
        Closure $event,
        bool $requiresAdmin = false,
        bool $requiresEditInfo = false,
        bool $creditActor = true,
        array $set = [],
    ): void {
        ['seq' => $seq, 'rev' => $rev] = $this->allocate($conversationId, $kind, $set, $actor, $requiresAdmin, $requiresEditInfo);

        $ticks = GroupTicks::mins($conversationId);

        if ($write($seq, $rev) === 0) {
            $this->refuse($conversationId, $actor, $requiresAdmin, $requiresEditInfo);
        }

        $this->messages->insert($conversationId, $seq, $rev, $event(), $creditActor);

        /*
         * A membership change moves the group tick exactly as an advance does: removing the
         * straggler who was holding delivery at 12 jumps the MIN to 447. Unconditional rather
         * than gated on the kind -- one branch fewer, and the cost is two aggregate reads
         * bounded by the 500 cap over the very rows step 2 just touched. `TicksUpdated` is
         * `afterCommit`, so a `MembershipUnchanged` rollback discards the frame along with
         * everything else it was reporting.
         */
        GroupTicks::broadcastIfMovedSince($conversationId, $ticks);
    }

    /**
     * The cap check.
     *
     * @throws ApiException 422 validation_failed `group_full`
     */
    public function requireRoom(int $conversationId, int $target, string $field): void
    {
        $counts = DB::selectOne(<<<'SQL'
            SELECT count(*) FILTER (WHERE left_at IS NULL)                        AS current,
                   count(*) FILTER (WHERE left_at IS NULL AND user_id = :target)  AS already_in
              FROM participants
             WHERE conversation_id = :cid
        SQL, ['target' => $target, 'cid' => $conversationId]);

        if ((int) $counts->already_in === 0 && (int) $counts->current + 1 > self::CAP) {
            // The rule name carries the limit so a client renders an accurate message without
            // hard-coding 500 into its own copy.
            throw ApiException::validation([$field => ['group_full']]);
        }
    }

    public function confirmAdmin(int $conversationId, int $actorId): int
    {
        $row = DB::selectOne(<<<'SQL'
            SELECT 1 AS ok
              FROM participants
             WHERE conversation_id = :cid AND user_id = :me
               AND role = 'admin' AND left_at IS NULL
        SQL, ['cid' => $conversationId, 'me' => $actorId]);

        return $row === null ? 0 : 1;
    }

    public function confirmEditInfo(int $conversationId, int $actorId): int
    {
        $row = DB::selectOne(<<<'SQL'
            SELECT 1 AS ok
              FROM participants p
              JOIN conversations c ON c.id = p.conversation_id
             WHERE p.conversation_id = :cid AND p.user_id = :me AND p.left_at IS NULL
               AND (p.role = 'admin' OR c.members_can_edit_info)
        SQL, ['cid' => $conversationId, 'me' => $actorId]);

        return $row === null ? 0 : 1;
    }

    /**
     * Step 1.
     *
     * @param  array<string, string|null>  $set
     * @return array{seq: int, rev: int}
     */
    private function allocate(int $conversationId, string $kind, array $set, ?int $actor, bool $requiresAdmin, bool $requiresEditInfo = false): array
    {
        $column = array_key_first($set);

        [$assign, $unchanged] = match ($column) {
            null => ['', ''],
            'title' => [
                ', title = CAST(:value AS varchar)',
                ' AND c.title IS DISTINCT FROM CAST(:value2 AS varchar)',
            ],
            'avatar_url' => [
                ', avatar_url = CAST(:value AS text)',
                ' AND c.avatar_url IS DISTINCT FROM CAST(:value2 AS text)',
            ],
            'description' => [
                ', description = CAST(:value AS varchar)',
                ' AND c.description IS DISTINCT FROM CAST(:value2 AS varchar)',
            ],
            // The two permission booleans. Bound as 'true'/'false' strings to keep $set's
            // string|null contract; the CAST is what makes them booleans, and IS DISTINCT FROM
            // makes a redundant change the same silent no-op an unchanged title is.
            'members_can_send' => [
                ', members_can_send = CAST(:value AS boolean)',
                ' AND c.members_can_send IS DISTINCT FROM CAST(:value2 AS boolean)',
            ],
            'members_can_edit_info' => [
                ', members_can_edit_info = CAST(:value AS boolean)',
                ' AND c.members_can_edit_info IS DISTINCT FROM CAST(:value2 AS boolean)',
            ],
            default => throw new ApiException(ErrorCode::ServerError),
        };

        $bindings = ['preview' => Preview::systemMarker($kind), 'cid' => $conversationId];

        if ($column !== null) {
            $bindings['value'] = $set[$column];
            $bindings['value2'] = $set[$column];
        }

        $allocation = DB::selectOne(<<<SQL
            UPDATE conversations c
               SET last_seq               = c.last_seq + 1,
                   last_rev               = c.last_rev + 1,
                   last_message_at        = now(),
                   last_message_preview   = :preview,
                   last_message_sender_id = NULL,
                   updated_at             = now(){$assign}
             WHERE c.id = :cid AND c.type = 'group'{$unchanged}
            RETURNING c.last_seq AS seq, c.last_rev AS rev
        SQL, $bindings);

        if ($allocation === null) {
            $this->refuse($conversationId, $actor, $requiresAdmin, $requiresEditInfo);
        }

        return ['seq' => (int) $allocation->seq, 'rev' => (int) $allocation->rev];
    }

    /**
     * The one classifier, run only when something matched nothing.
     *
     * @throws ApiException|MembershipUnchanged
     */
    private function refuse(int $conversationId, ?int $actor, bool $requiresAdmin, bool $requiresEditInfo = false): never
    {
        if ($actor === null) {
            /*
             * Unreachable by construction. The only null-actor event is succession, whose
             * target was selected by a probe held under step 1's lock inside this same
             * transaction, so its write cannot match nothing. If it does, the invariant is
             * broken and that must reach the logs rather than be reported as a client error.
             */
            EventLog::critical('group.succession_write_missed', ['conversation_id' => $conversationId]);

            throw new ApiException(ErrorCode::ServerError);
        }

        $row = DB::selectOne(<<<'SQL'
            SELECT p.role, c.members_can_edit_info
              FROM conversations c
              JOIN participants p
                ON p.conversation_id = c.id AND p.user_id = :me AND p.left_at IS NULL
             WHERE c.id = :cid AND c.type = 'group'
        SQL, ['me' => $actor, 'cid' => $conversationId]);

        if ($row === null) {
            throw ApiException::notFound();
        }

        if ($requiresAdmin && $row->role !== 'admin') {
            throw ApiException::validation(ConversationGate::ADMIN_REQUIRED);
        }

        if ($requiresEditInfo && $row->role !== 'admin' && ! $row->members_can_edit_info) {
            throw ApiException::validation(ConversationGate::ADMIN_REQUIRED);
        }

        throw new MembershipUnchanged;
    }
}
