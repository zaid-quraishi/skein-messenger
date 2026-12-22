<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Exceptions\ApiException;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;

/**
 * Promote or demote a participant. Admin only.
 *
 * One code path, one route, one body field. Promotion and demotion differ by the value of
 * `role` and nothing else, so `/promote` + `/demote` would be two handlers, two guards and two
 * places to forget the last-admin rule.
 */
final class SetParticipantRole
{
    public function __construct(private readonly MembershipTransaction $transaction) {}

    public function handle(int $conversationId, int $actorId, int $targetId, string $role): void
    {
        if (! in_array($role, ['member', 'admin'], true)) {
            throw ApiException::validation(['role' => ['unsupported']]);
        }

        $this->transaction->run(function (MembershipTransaction $tx) use ($conversationId, $actorId, $targetId, $role) {
            $tx->event(
                $conversationId,
                $role === 'admin' ? SystemEvent::MEMBER_PROMOTED : SystemEvent::MEMBER_DEMOTED,
                $actorId,
                write: function () use ($conversationId, $actorId, $targetId, $role) {
                    // Checked here rather than before the transaction, for the same reason the
                    // cap is: only after step 1's lock is the answer stable, because every
                    // operation that could change the admin count takes that lock first.
                    $this->requireAnotherAdmin($conversationId, $targetId, $role);

                    return DB::update(<<<'SQL'
                        UPDATE participants p
                           SET role = :role, updated_at = now()
                         WHERE p.conversation_id = :cid
                           AND p.user_id = :target
                           AND p.left_at IS NULL
                           AND p.role <> :role2
                           AND EXISTS (SELECT 1 FROM participants a
                                        WHERE a.conversation_id = :cid2
                                          AND a.user_id = :me
                                          AND a.role = 'admin'
                                          AND a.left_at IS NULL)
                    SQL, [
                        'role' => $role,
                        'cid' => $conversationId,
                        'target' => $targetId,
                        'role2' => $role,
                        'cid2' => $conversationId,
                        'me' => $actorId,
                    ]);
                },
                event: fn () => $role === 'admin'
                    ? SystemEvent::memberPromoted($actorId, $targetId)
                    : SystemEvent::memberDemoted($actorId, $targetId),
                requiresAdmin: true,
            );
        });
    }

    /**
     * Refuse a demotion that would leave a populated group with zero admins.
     *
     * The group is necessarily still populated afterwards -- the demoted user remains a
     * participant, just not an admin -- so "is there another current admin" is the whole test,
     * and it holds for the solo-admin case too. A promotion can never break the invariant and
     * is not checked.
     *
     * @throws ApiException 422 validation_failed `last_admin`
     */
    private function requireAnotherAdmin(int $conversationId, int $targetId, string $role): void
    {
        if ($role !== 'member') {
            return;
        }

        $counts = DB::selectOne(<<<'SQL'
            SELECT count(*) FILTER (WHERE left_at IS NULL AND role = 'admin' AND user_id <> :target)  AS others,
                   count(*) FILTER (WHERE left_at IS NULL AND role = 'admin' AND user_id = :target2)  AS target_is_admin
              FROM participants
             WHERE conversation_id = :cid
        SQL, ['target' => $targetId, 'target2' => $targetId, 'cid' => $conversationId]);

        if ((int) $counts->target_is_admin === 1 && (int) $counts->others === 0) {
            throw ApiException::validation(['role' => ['last_admin']]);
        }
    }
}
