<?php

declare(strict_types=1);

namespace App\Actions\Calls;

use App\Events\CallSignal;
use Illuminate\Support\Facades\DB;

/**
 * The one guarded transition every verb shares: an UPDATE that names the state it expects to
 * leave, so a raced transition matches zero rows and the caller answers 409 with what the row
 * actually says now. Answer, decline, end, cancel and timeout are all this statement with
 * different parameters; writing five copies would be five chances for one of them to forget
 * the guard.
 */
final class TransitionCall
{
    /**
     * @param  list<string>  $fromStates
     * @return object|null the transitioned row, or null when the guard missed
     */
    public function to(
        int $callId,
        array $fromStates,
        string $toState,
        ?string $reason,
        ?string $requireRole = null,
        ?int $userId = null,
    ): ?object {
        $roleClause = match ($requireRole) {
            'caller' => 'AND caller_user_id = :uid',
            'callee' => 'AND callee_user_id = :uid',
            'either' => 'AND (caller_user_id = :uid OR callee_user_id = :uid2)',
            default => '',
        };
        $states = "'".implode("','", $fromStates)."'";

        $params = ['to' => $toState, 'reason' => $reason, 'id' => $callId];
        if ($requireRole === 'either') {
            $params += ['uid' => $userId, 'uid2' => $userId];
        } elseif ($requireRole !== null) {
            $params += ['uid' => $userId];
        }

        return DB::selectOne(<<<SQL
            UPDATE calls
               SET state = :to,
                   reason = :reason,
                   answered_at = CASE WHEN :to2 = 'active' THEN now() ELSE answered_at END,
                   ended_at    = CASE WHEN :to3 = 'ended'  THEN now() ELSE ended_at    END
             WHERE id = :id AND state IN ({$states}) {$roleClause}
            RETURNING id, conversation_id, caller_user_id, callee_user_id, state, reason
        SQL, $params + ['to2' => $toState, 'to3' => $toState]);
    }

    /** The 409 body's truth: what the row says after a guard missed. */
    public function current(int $callId): ?object
    {
        return DB::selectOne(
            'SELECT id, conversation_id, caller_user_id, callee_user_id, state, reason FROM calls WHERE id = :id',
            ['id' => $callId],
        );
    }

    /**
     * Fan a lifecycle frame to every device of both participants.
     *
     * `PlaceCall` already refuses to ring a deleted peer, so `call.offer`'s own audience is
     * provably safe on arrival. But a call outlives that one check: either party can delete
     * their account while a call they are still party to is ringing or active, and every later
     * frame (answer/decline/end/ice, including `TimeoutCall`'s own `call.end`) came through
     * here unconditionally.
     */
    public function fan(string $t, object $call, array $d): void
    {
        $ids = array_values(array_unique([(int) $call->caller_user_id, (int) $call->callee_user_id]));

        $live = DB::select(
            'SELECT id FROM users WHERE id = ANY(CAST(:ids AS bigint[])) AND deleted_at IS NULL',
            ['ids' => '{'.implode(',', $ids).'}'],
        );

        $recipients = array_map(fn (object $r) => (int) $r->id, $live);

        if ($recipients === []) {
            return;
        }

        CallSignal::dispatch($t, $recipients, (int) $call->conversation_id, ['call_id' => (int) $call->id] + $d);
    }
}
