<?php

declare(strict_types=1);

namespace App\Actions\Calls;

use App\Events\CallSignal;
use App\Jobs\TimeoutCall;
use App\Support\Present;
use Illuminate\Database\UniqueConstraintViolationException;
use Illuminate\Support\Facades\DB;

/**
 * Place a 1:1 voice call.
 *
 * The peer resolution inherits the messaging path's one-statement discipline: DM-ness, the
 * caller's live membership, ACCEPTANCE and the two-directional block are one SELECT whose
 * zero-row outcome is the same 404 a non-participant and a missing conversation get — a caller
 * cannot learn which.
 */
final class PlaceCall
{
    /** @return array{call: object, busy: bool}|null null = not placeable (404) */
    public function handle(int $conversationId, int $callerId, ?int $callerDeviceId, string $sdp, string $kind = 'voice'): ?array
    {
        $peer = DB::selectOne(<<<'SQL'
            SELECT other.user_id AS peer_id, u.display_name AS peer_name
              FROM conversations c
              JOIN participants me    ON me.conversation_id = c.id
                                     AND me.user_id = :caller AND me.left_at IS NULL
                                     AND me.accepted_at IS NOT NULL
              JOIN participants other ON other.conversation_id = c.id
                                     AND other.user_id <> :caller2 AND other.left_at IS NULL
                                     AND other.accepted_at IS NOT NULL
              JOIN users u            ON u.id = other.user_id AND u.deleted_at IS NULL
             WHERE c.id = :cid AND c.type = 'dm'
               AND NOT EXISTS (SELECT 1 FROM blocks b
                                WHERE (b.blocker_id = other.user_id AND b.blocked_id = :caller3)
                                   OR (b.blocker_id = :caller4 AND b.blocked_id = other.user_id))
        SQL, [
            'caller' => $callerId, 'caller2' => $callerId,
            'cid' => $conversationId,
            'caller3' => $callerId, 'caller4' => $callerId,
        ]);

        if ($peer === null) {
            return null;
        }

        $calleeId = (int) $peer->peer_id;

        try {
            $result = DB::transaction(function () use ($conversationId, $callerId, $callerDeviceId, $calleeId, $kind) {
                $busy = DB::selectOne(<<<'SQL'
                    SELECT 1 AS b FROM calls
                     WHERE state IN ('ringing','active')
                       AND (caller_user_id IN (:a1, :b1) OR callee_user_id IN (:a2, :b2))
                     LIMIT 1
                SQL, ['a1' => $callerId, 'b1' => $calleeId, 'a2' => $callerId, 'b2' => $calleeId]) !== null;

                $row = DB::selectOne(<<<'SQL'
                    INSERT INTO calls (conversation_id, caller_user_id, caller_device_id,
                                       callee_user_id, kind, state, reason, ended_at)
                    VALUES (:cid, :caller, :device, :callee, :kind,
                            CASE WHEN :busy THEN 'ended' ELSE 'ringing' END,
                            CASE WHEN :busy2 THEN 'busy' ELSE NULL END,
                            CASE WHEN :busy3 THEN now() ELSE NULL END)
                    RETURNING id, kind, state, reason, created_at
                SQL, [
                    'cid' => $conversationId, 'caller' => $callerId,
                    'device' => $callerDeviceId, 'callee' => $calleeId, 'kind' => $kind,
                    'busy' => $busy, 'busy2' => $busy, 'busy3' => $busy,
                ]);

                return ['row' => $row, 'busy' => $busy];
            });
        } catch (UniqueConstraintViolationException) {
            // The partial index saw a live call the EXISTS predated. Same busy, discovered at
            // commit; nothing was fanned out and nothing rang.
            return ['call' => (object) ['id' => null, 'state' => 'ended', 'reason' => 'busy'], 'busy' => true];
        }

        $row = $result['row'];

        if (! $result['busy']) {
            $caller = DB::selectOne('SELECT display_name FROM users WHERE id = :id', ['id' => $callerId]);
            CallSignal::dispatch('call.offer', [$calleeId, $callerId], $conversationId, [
                'call_id' => (int) $row->id,
                'kind' => $kind,
                'caller' => ['user_id' => (string) $callerId, 'display_name' => (string) ($caller->display_name ?? '')],
                'sdp' => $sdp,
                'at' => Present::stamp($row->created_at),
            ]);
            TimeoutCall::dispatch((int) $row->id)->delay(now()->addSeconds(TimeoutCall::RING_SECONDS));
        }

        return ['call' => $row, 'busy' => $result['busy']];
    }
}
