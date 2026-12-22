<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Exceptions\ApiException;
use App\Models\User;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;

/**
 * Add one user to a group.
 *
 * One target per call, named by username.
 */
final class AddMember
{
    public function __construct(private readonly MembershipTransaction $transaction) {}

    /** @return int the added user's id */
    public function handle(int $conversationId, int $actorId, string $username): int
    {
        $target = $this->resolve($username);

        $this->transaction->run(function (MembershipTransaction $tx) use ($conversationId, $actorId, $target) {
            $tx->event(
                $conversationId,
                SystemEvent::MEMBER_ADDED,
                $actorId,
                write: function () use ($tx, $conversationId, $actorId, $target) {
                    /*
                     * The cap is checked HERE, inside the write closure, because that is the
                     * only place that runs after step 1's lock and before the row is written
                     * -- which is the entire basis of its race-freedom. Throwing rolls the
                     * allocation back with everything else.
                     */
                    $tx->requireRoom($conversationId, $target, 'username');

                    /*
                     * `joined_at` is `clock_timestamp()`, not `now()`. `now()` is
                     * `transaction_timestamp()`, which is exactly right where a tie is the
                     * point -- creation writes every initial member at one instant
                     * deliberately -- and wrong here, where the value means "the moment of
                     * this addition" and must sort strictly after every membership that
                     * preceded it. It is also what makes the rejoin-resets-tenure property
                     * assertable at all: a feature test runs inside one wrapping transaction,
                     * so `now()` would tie the re-addition to the creation it is supposed to
                     * postdate. Every other column keeps `now()`.
                     */
                    return DB::affectingStatement(<<<'SQL'
                        INSERT INTO participants (conversation_id, user_id, role, joined_at, updated_at)
                        SELECT :cid, :target, 'member', clock_timestamp(), now()
                         WHERE EXISTS (SELECT 1 FROM participants me
                                        WHERE me.conversation_id = :cid2
                                          AND me.user_id = :me
                                          AND me.left_at IS NULL)
                        ON CONFLICT (conversation_id, user_id) DO UPDATE
                           SET left_at    = NULL,
                               joined_at  = clock_timestamp(),
                               role       = 'member',
                               updated_at = now()
                         WHERE participants.left_at IS NOT NULL
                    SQL, [
                        'cid' => $conversationId,
                        'target' => $target,
                        'cid2' => $conversationId,
                        'me' => $actorId,
                    ]);
                },
                event: fn () => SystemEvent::memberAdded($actorId, $target),
            );
        }, targetUserIds: [$target], targetField: 'username');

        return $target;
    }

    /**
     * Case-insensitive through `citext`, and a provisional account (`username IS NULL`) is
     * unreachable by definition -- the same non-disclosure rule the DM route applies to
     * `peer_user_id`.
     */
    private function resolve(string $username): int
    {
        $id = User::query()
            ->where('username', mb_strtolower(trim($username), 'UTF-8'))
            ->whereNotNull('username')
            ->whereNull('deleted_at')
            ->value('id');

        if ($id === null) {
            throw ApiException::validation(['username' => ['unknown']]);
        }

        return (int) $id;
    }
}
