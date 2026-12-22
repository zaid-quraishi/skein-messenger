<?php

declare(strict_types=1);

namespace App\Actions\Sync;

use App\Support\ConversationSerialiser;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;

/**
 * The metadata delta -- the endpoint the message protocol was missing.
 *
 * `/sync` returns messages. A client that was offline when it was added to a conversation, when
 * a peer renamed themselves, or when it pinned something from another device needs conversation
 * rows, participant rows and user profiles -- and none of those are messages, so none of them
 * move a `rev`. This is where they come from, and nowhere else.
 */
final class FetchConversationDelta
{
    public function __construct(private readonly ConversationSerialiser $serialiser) {}

    /** @return array<string, mixed> */
    public function handle(int $userId, ?string $since, int $limit): array
    {
        $limit = max(1, min($limit, (int) config('skein.conv_delta.limit_max')));
        $skew = (int) config('skein.conv_delta.cursor_skew');

        /*
         * One statement carries the page, the has_more probe and the badge.
         *
         * `badge` is a LEFT JOIN from a guaranteed single row rather than a column on the page,
         * so an empty page still answers with a badge -- which is the whole point: a freshly
         * woken device must agree with a continuously-online one without fetching a single
         * message.
         */
        $rows = DB::select(<<<'SQL'
            WITH mine AS (
                SELECT c.id,
                       GREATEST(c.updated_at, p.updated_at)          AS delta_at,
                       GREATEST(c.last_seq - p.last_read_seq, 0)     AS unread_count,
                       p.muted_until,
                       p.accepted_at,
                       p.archived_at,
                       p.updated_at                                  AS participant_updated_at
                  FROM participants p
                  JOIN conversations c ON c.id = p.conversation_id
                 WHERE p.user_id = :me AND p.left_at IS NULL
            ),
            badge AS (
                SELECT COALESCE(SUM(unread_count), 0)::bigint AS badge
                  FROM mine
                 WHERE accepted_at IS NOT NULL
                   AND archived_at IS NULL
                   AND (muted_until IS NULL OR muted_until <= now())
            ),
            page AS (
                SELECT id, delta_at, participant_updated_at
                  FROM mine
                 WHERE CAST(:since AS timestamptz) IS NULL
                    OR delta_at > CAST(:since2 AS timestamptz)
                 ORDER BY delta_at ASC, id ASC
                 LIMIT :limit
            )
            SELECT b.badge, p.id, p.delta_at, p.participant_updated_at,
                   now() AS server_time
              FROM badge b
              LEFT JOIN page p ON true
             ORDER BY p.delta_at ASC NULLS LAST, p.id ASC
        SQL, [
            'me' => $userId,
            'since' => $since,
            'since2' => $since,
            'limit' => $limit + 1,
        ]);

        $badge = (int) ($rows[0]->badge ?? 0);
        $serverTime = CarbonImmutable::parse((string) ($rows[0]->server_time ?? CarbonImmutable::now()));

        $page = array_values(array_filter($rows, fn (object $r) => $r->id !== null));

        $hasMore = count($page) > $limit;

        if ($hasMore) {
            $page = array_slice($page, 0, $limit);
        }

        $ids = array_map(fn (object $r) => (int) $r->id, $page);

        // Keyset pagination: when the page is truncated the next cursor is the last delivered
        // row's own position, not the wall clock -- advancing to now() would silently skip
        // everything the limit cut off.
        $nextSince = $hasMore && $page !== []
            ? CarbonImmutable::parse((string) end($page)->delta_at)->subSeconds($skew)
            : $serverTime->subSeconds($skew);

        ['conversations' => $conversations] = $this->serialiser->forUser($userId, $ids, allUsers: false);

        return [
            'server_time' => $serverTime->toIso8601ZuluString('millisecond'),
            'next_since' => $nextSince->toIso8601ZuluString('millisecond'),
            'has_more' => $hasMore,
            'conversations' => $conversations,
            'users' => $this->referencedUsers($conversations, $page, $since),
            'badge' => $badge,
            'removed' => $this->removed($userId, $since, $ids),
            'folders' => $this->folders($userId),
        ];
    }

    /**
     * The requester's complete folder set, on every response.
     *
     * One index-only scan on `folders_user_idx (user_id, position, id)`, whose column order IS
     * this `ORDER BY` -- so the ordering is free and `position` ties break on `id`, which is
     * what makes a strip with duplicate positions still render deterministically.
     *
     * @return list<array{id: int, name: string, position: int}>
     */
    private function folders(int $userId): array
    {
        $rows = DB::select(<<<'SQL'
            SELECT f.id, f.name, f.position
              FROM folders f
             WHERE f.user_id = :me
             ORDER BY f.position ASC, f.id ASC
        SQL, ['me' => $userId]);

        return array_map(fn (object $f) => [
            'id' => (int) $f->id,
            'name' => $f->name,
            'position' => (int) $f->position,
        ], $rows);
    }

    /**
     * Conversations the requester has been removed from or has left.
     *
     * @param  list<int>  $pageIds
     * @return list<int>
     */
    private function removed(int $userId, ?string $since, array $pageIds): array
    {
        $rows = DB::select(<<<'SQL'
            SELECT p.conversation_id
              FROM participants p
             WHERE p.user_id = :me
               AND p.left_at IS NOT NULL
               AND (CAST(:since AS timestamptz) IS NULL
                    OR p.updated_at > CAST(:since2 AS timestamptz))
             ORDER BY p.conversation_id
        SQL, ['me' => $userId, 'since' => $since, 'since2' => $since]);

        return array_values(array_diff(
            array_map(fn (object $r) => (int) $r->conversation_id, $rows),
            $pageIds,
        ));
    }

    /**
     * Condition (3): changed profiles for every returned conversation, plus every profile
     * referenced by a conversation that is newly visible.
     *
     * @param  list<array<string, mixed>>  $conversations
     * @param  list<object>  $page
     * @return list<array<string, mixed>>
     */
    private function referencedUsers(array $conversations, array $page, ?string $since): array
    {
        $newlyVisible = [];

        foreach ($page as $row) {
            if ($since === null || CarbonImmutable::parse((string) $row->participant_updated_at)->gt($since)) {
                $newlyVisible[(int) $row->id] = true;
            }
        }

        $always = [];
        $changed = [];

        foreach ($conversations as $conversation) {
            foreach ($conversation['participants'] as $participant) {
                if (isset($newlyVisible[$conversation['id']])) {
                    $always[$participant['user_id']] = true;
                } else {
                    $changed[$participant['user_id']] = true;
                }
            }
        }

        $users = $this->serialiser->users(array_keys($always));

        $onlyChanged = array_values(array_diff(array_keys($changed), array_keys($always)));

        foreach ($this->serialiser->users($onlyChanged, $since) as $user) {
            $users[] = $user;
        }

        foreach ($this->deletedGroupMembers($conversations, $since, array_column($users, 'id')) as $user) {
            $users[] = $user;
        }

        usort($users, fn (array $a, array $b) => $a['id'] <=> $b['id']);

        return $users;
    }

    /**
     * @param  list<array<string, mixed>>  $conversations
     * @param  list<int>  $alreadyKnown
     * @return list<array<string, mixed>>
     */
    private function deletedGroupMembers(array $conversations, ?string $since, array $alreadyKnown): array
    {
        if ($since === null || $conversations === []) {
            return [];
        }

        $conversationIds = array_map(fn (array $c) => (int) $c['id'], $conversations);

        $rows = DB::select(<<<'SQL'
            SELECT DISTINCT u.id
              FROM users u
              JOIN participants p ON p.user_id = u.id
             WHERE u.deleted_at > CAST(:since AS timestamptz)
               AND p.conversation_id = ANY(CAST(:cids AS bigint[]))
        SQL, [
            'since' => $since,
            'cids' => '{'.implode(',', $conversationIds).'}',
        ]);

        $ids = array_values(array_diff(
            array_map(fn (object $r) => (int) $r->id, $rows),
            $alreadyKnown,
        ));

        return $this->serialiser->users($ids);
    }
}
