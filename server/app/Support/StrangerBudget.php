<?php

declare(strict_types=1);

namespace App\Support;

use App\Exceptions\ApiException;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\RateLimiter;

/**
 * How many people a user may reach by bare id, in an hour, without already sharing a
 * conversation with them.
 *
 * Ids are sequential, and three requests take one and end in that person's profile: `POST
 * /conversations` returns it, `PUT /blocks/{id}` puts it in `GET /blocks`, and a contact card
 * carries it. All three draw on this one budget, so walking the user table through any of them
 * stops at the same small number. A person starting chats, blocking or sharing contacts by hand
 * never gets near it.
 */
final class StrangerBudget
{
    public const PER_HOUR = 30;

    public static function charge(int $userId): void
    {
        $key = 'stranger:'.$userId;

        if (RateLimiter::hit($key, 3600) > self::PER_HOUR) {
            throw ApiException::rateLimited(RateLimiter::availableIn($key));
        }
    }

    /**
     * Free for yourself and for anybody you share a conversation with: you can already
     * see their profile, so nothing new is disclosed.
     */
    public static function chargeUnlessKnown(int $userId, int $targetId): void
    {
        if ($targetId === $userId) {
            return;
        }

        $known = (bool) DB::scalar(<<<'SQL'
            SELECT EXISTS (
                SELECT 1
                  FROM participants mine
                  JOIN participants theirs ON theirs.conversation_id = mine.conversation_id
                 WHERE mine.user_id = :me AND mine.left_at IS NULL AND theirs.user_id = :target)
        SQL, ['me' => $userId, 'target' => $targetId]);

        if (! $known) {
            self::charge($userId);
        }
    }
}
