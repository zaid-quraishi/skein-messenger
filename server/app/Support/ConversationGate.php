<?php

declare(strict_types=1);

namespace App\Support;

use App\Exceptions\ApiException;
use App\Models\Conversation;
use Illuminate\Support\Facades\DB;

/**
 * The single access gate every conversation-scoped route goes through.
 *
 * Existence and participation are resolved by one query and collapse to one failure, so a
 * conversation the requester does not participate in fails identically to one that does not
 * exist -- same status, same shape, same code, no distinguishing field. Writing them as two
 * checks would make the disclosure a one-line refactor away at all times; writing them as one
 * makes it impossible.
 */
final class ConversationGate
{
    /**
     * The one refusal that is deliberately NOT indistinguishable.
     *
     * A requester who lacks the `admin` role already holds the group's roster and their own
     * role, so there is nothing left to conceal and a client should be able to say *why* the
     * action was refused. 422 `validation_failed` is permanent under the envelope's
     * classification, so an outbox drops it rather than retrying forever.
     *
     * Declared here, used by both this gate and `MembershipTransaction`'s post-failure
     * classifier, so the two cannot drift into two different fields.
     *
     * @var array<string, list<string>>
     */
    public const ADMIN_REQUIRED = ['role' => ['admin_required']];

    /** @throws ApiException 404 not_found, for both "not yours" and "no such thing" */
    public function participation(int $userId, mixed $conversationId): Conversation
    {
        $id = $this->asId($conversationId);

        $row = $id === null ? null : DB::selectOne(<<<'SQL'
            SELECT c.id
              FROM conversations c
              JOIN participants p
                ON p.conversation_id = c.id AND p.user_id = :me AND p.left_at IS NULL
             WHERE c.id = :cid
        SQL, ['me' => $userId, 'cid' => $id]);

        if ($row === null) {
            throw ApiException::notFound();
        }

        return Conversation::query()->findOrFail($row->id);
    }

    /**
     * The group gate.
     *
     * It answers "may you see this conversation at all", and -- when `$requireAdmin` -- "does
     * your role plausibly permit this". It is not the authorisation decision. Its answer is
     * already stale by the time the transaction opens: the requester can be demoted, removed,
     * or can leave in the microseconds between this SELECT and the guarded write. The real gate
     * is the `WHERE` clause of step 2 inside `MembershipTransaction`, which re-derives both
     * facts against the state the atomic unit observes, and `MembershipTransaction` reaches
     * exactly the same three verdicts from it.
     *
     * @throws ApiException 404 not_found for nonexistent / not-a-participant /
     *                      not-a-group; 422 validation_failed `admin_required`
     *                      for a participant who is not an admin
     */
    public function group(int $userId, mixed $conversationId, bool $requireAdmin = false, bool $requireEditInfo = false): Conversation
    {
        $id = $this->asId($conversationId);

        $row = $id === null ? null : DB::selectOne(<<<'SQL'
            SELECT c.id, p.role, c.members_can_edit_info
              FROM conversations c
              JOIN participants p
                ON p.conversation_id = c.id AND p.user_id = :me AND p.left_at IS NULL
             WHERE c.id = :cid AND c.type = 'group'
        SQL, ['me' => $userId, 'cid' => $id]);

        if ($row === null) {
            throw ApiException::notFound();
        }

        if ($requireAdmin && $row->role !== 'admin') {
            throw ApiException::validation(self::ADMIN_REQUIRED);
        }

        if ($requireEditInfo && $row->role !== 'admin' && ! $row->members_can_edit_info) {
            throw ApiException::validation(self::ADMIN_REQUIRED);
        }

        return Conversation::query()->findOrFail($row->id);
    }

    private function asId(mixed $value): ?int
    {
        if (is_int($value)) {
            return $value > 0 ? $value : null;
        }

        return is_string($value) && ctype_digit($value) && (int) $value > 0 ? (int) $value : null;
    }
}
