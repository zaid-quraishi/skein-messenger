<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Exceptions\ApiException;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;

/** The invite door: preview a group by its code, or walk through it. */
final class JoinByInvite
{
    public function __construct(private readonly MembershipTransaction $transaction) {}

    /** @return array{title: ?string, avatar_url: ?string, member_count: int} */
    public function preview(string $code): array
    {
        $row = DB::selectOne(<<<'SQL'
            SELECT c.title, c.avatar_url,
                   (SELECT count(*)::int FROM participants p
                     WHERE p.conversation_id = c.id AND p.left_at IS NULL) AS member_count
              FROM conversations c
             WHERE c.invite_code = :code AND c.type = 'group'
        SQL, ['code' => $code]);

        if ($row === null) {
            throw ApiException::notFound();
        }

        return [
            'title' => $row->title,
            'avatar_url' => $row->avatar_url,
            'member_count' => (int) $row->member_count,
        ];
    }

    /** @return int the conversation id, for the client to open */
    public function join(string $code, int $userId): int
    {
        $conversationId = 0;

        $this->transaction->run(function (MembershipTransaction $tx) use ($code, $userId, &$conversationId) {
            $resolved = DB::selectOne(<<<'SQL'
                SELECT c.id
                  FROM conversations c
                 WHERE c.invite_code = :code AND c.type = 'group'
                   FOR NO KEY UPDATE
            SQL, ['code' => $code]);

            if ($resolved === null) {
                throw ApiException::notFound();
            }

            $conversationId = (int) $resolved->id;

            $tx->event(
                $conversationId,
                SystemEvent::MEMBER_JOINED,
                $userId,
                write: function () use ($tx, $conversationId, $userId) {
                    $tx->requireRoom($conversationId, $userId, 'code');

                    return DB::affectingStatement(<<<'SQL'
                        INSERT INTO participants (conversation_id, user_id, role, joined_at, updated_at)
                        VALUES (:cid, :me, 'member', clock_timestamp(), now())
                        ON CONFLICT (conversation_id, user_id) DO UPDATE
                           SET left_at    = NULL,
                               joined_at  = clock_timestamp(),
                               role       = 'member',
                               updated_at = now()
                         WHERE participants.left_at IS NOT NULL
                    SQL, ['cid' => $conversationId, 'me' => $userId]);
                },
                event: fn () => SystemEvent::memberJoined($userId),
                /*
                 * The ONE caller that declines the actor credit. The joiner is this event's
                 * actor, so the default would advance their read watermark to the join's own
                 * `seq` -- marking the group's entire history read, and destroying the reading
                 * position a RETURNING member is required to carry across the gap. See
                 * `CreateSystemMessage::insert()` for the full argument.
                 */
                creditActor: false,
            );
        }, targetUserIds: [$userId], targetField: 'code');

        return $conversationId;
    }
}
