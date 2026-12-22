<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Exceptions\ApiException;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;

/**
 * Remove one participant from a group. Admin only.
 *
 * The guard carries both facts in one statement: the target must be a CURRENT participant, and
 * the requester must be a current `admin`. Neither is read earlier in the request, cached, or
 * supplied by the client, so an admin whose own demotion commits while their removal is in
 * flight has that removal refused against the state the write observes.
 */
final class RemoveMember
{
    public function __construct(private readonly MembershipTransaction $transaction) {}

    public function handle(int $conversationId, int $actorId, int $targetId): void
    {
        if ($targetId === $actorId) {
            throw ApiException::validation(['user_id' => ['use_leave']]);
        }

        $this->transaction->run(function (MembershipTransaction $tx) use ($conversationId, $actorId, $targetId) {
            $tx->event(
                $conversationId,
                SystemEvent::MEMBER_REMOVED,
                $actorId,
                write: fn () => DB::update(<<<'SQL'
                    UPDATE participants p
                       SET left_at = now(), updated_at = now()
                     WHERE p.conversation_id = :cid
                       AND p.user_id = :target
                       AND p.left_at IS NULL
                       AND EXISTS (SELECT 1 FROM participants a
                                    WHERE a.conversation_id = :cid2
                                      AND a.user_id = :me
                                      AND a.role = 'admin'
                                      AND a.left_at IS NULL)
                SQL, [
                    'cid' => $conversationId,
                    'target' => $targetId,
                    'cid2' => $conversationId,
                    'me' => $actorId,
                ]),
                event: fn () => SystemEvent::memberRemoved($actorId, $targetId),
                requiresAdmin: true,
            );
        });
    }
}
