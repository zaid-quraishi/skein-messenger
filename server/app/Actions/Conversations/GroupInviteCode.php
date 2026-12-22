<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Exceptions\ApiException;
use App\Support\ConversationGate;
use Illuminate\Database\QueryException;
use Illuminate\Support\Facades\DB;

/**
 * The admin's three verbs on a group's invite code.
 *
 * Deliberately NOT `MembershipTransaction`: the code is not conversation history. Reading,
 * minting and revoking it mint no system message, advance no `seq` or `rev`, and bump no
 * `updated_at` -- announcing a reset would advertise that a leak was feared, and the code is
 * not served in any delta, so there is nothing for devices to refresh. Each verb is one guarded
 * statement whose `WHERE` carries the whole authorisation (current admin of a group), and zero
 * rows is classified by the same probe shape `MembershipTransaction` uses: not a current group
 * participant -> 404; participant but not admin -> 422 `admin_required`.
 */
final class GroupInviteCode
{
    /** @return string|null the current code */
    public function read(int $conversationId, int $actorId): ?string
    {
        $row = DB::selectOne(<<<'SQL'
            SELECT c.invite_code, p.role
              FROM conversations c
              JOIN participants p
                ON p.conversation_id = c.id AND p.user_id = :me AND p.left_at IS NULL
             WHERE c.id = :cid AND c.type = 'group'
        SQL, ['me' => $actorId, 'cid' => $conversationId]);

        if ($row === null) {
            throw ApiException::notFound();
        }

        if ($row->role !== 'admin') {
            throw ApiException::validation(ConversationGate::ADMIN_REQUIRED);
        }

        return $row->invite_code;
    }

    /** @return string the fresh code */
    public function mint(int $conversationId, int $actorId): string
    {
        foreach ([self::generate(), self::generate()] as $code) {
            try {
                $updated = DB::update(<<<'SQL'
                    UPDATE conversations c
                       SET invite_code = :code
                     WHERE c.id = :cid AND c.type = 'group'
                       AND EXISTS (SELECT 1 FROM participants a
                                    WHERE a.conversation_id = c.id AND a.user_id = :me
                                      AND a.role = 'admin' AND a.left_at IS NULL)
                SQL, ['code' => $code, 'cid' => $conversationId, 'me' => $actorId]);
            } catch (QueryException $e) {
                if (($e->errorInfo[0] ?? null) === '23505') {
                    continue;
                }

                throw $e;
            }

            if ($updated === 0) {
                $this->classify($conversationId, $actorId);
            }

            return $code;
        }

        // Two 128-bit collisions in a row is not randomness, it is a broken RNG.
        throw ApiException::validation(['invite' => ['unavailable']]);
    }

    public function revoke(int $conversationId, int $actorId): void
    {
        $updated = DB::update(<<<'SQL'
            UPDATE conversations c
               SET invite_code = NULL
             WHERE c.id = :cid AND c.type = 'group'
               AND EXISTS (SELECT 1 FROM participants a
                            WHERE a.conversation_id = c.id AND a.user_id = :me
                              AND a.role = 'admin' AND a.left_at IS NULL)
        SQL, ['cid' => $conversationId, 'me' => $actorId]);

        // Revoking an already-codeless group still matches the row (no DISTINCT guard), so
        // zero rows here means unauthorised, never "nothing to do" -- which is what makes
        // revocation idempotent without a special case.
        if ($updated === 0) {
            $this->classify($conversationId, $actorId);
        }
    }

    public static function generate(): string
    {
        return rtrim(strtr(base64_encode(random_bytes(16)), '+/', '-_'), '=');
    }

    /**
     * @throws ApiException 404 for non-participant/DM/nonexistent alike;
     *                      422 `admin_required` for a member
     */
    private function classify(int $conversationId, int $actorId): never
    {
        $row = DB::selectOne(<<<'SQL'
            SELECT p.role
              FROM conversations c
              JOIN participants p
                ON p.conversation_id = c.id AND p.user_id = :me AND p.left_at IS NULL
             WHERE c.id = :cid AND c.type = 'group'
        SQL, ['me' => $actorId, 'cid' => $conversationId]);

        if ($row === null || $row->role === 'admin') {
            // An admin whose guarded write matched nothing lost a race with their own removal
            // or demotion; re-probing found them an admin again only if it un-raced, and
            // either way disclosure folds to 404.
            throw ApiException::notFound();
        }

        throw ApiException::validation(ConversationGate::ADMIN_REQUIRED);
    }
}
