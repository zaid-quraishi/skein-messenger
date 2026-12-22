<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Actions\Messaging\CreateSystemMessage;
use App\Exceptions\ApiException;
use App\Models\User;
use App\Support\GroupTitle;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;

/**
 * Group creation.
 *
 * One transaction, three writes, atomic in every respect: the conversation, every participant
 * record and the `group_created` system message all exist, or none of them does.
 *
 * A DM has a natural identity -- the ordered pair of its two users -- and
 * `FindOrCreateDirectConversation` leans on it.
 */
final class CreateGroup
{
    public function __construct(private readonly CreateSystemMessage $messages) {}

    /**
     * `$title` is `mixed` rather than `string` on purpose: an omitted or non-string title is a
     * client error the API must answer with the same permanent 422 as a blank one, and a typed
     * parameter would make it a `TypeError` and a 500. `GroupTitle` owns every title rule,
     * including "there isn't one".
     *
     * @param  list<string>  $usernames  initial members, resolved case-insensitively
     * @return array{id: int, created: bool, user_ids: list<int>}
     */
    public function handle(int $creatorId, mixed $title, ?string $avatarUrl, array $usernames, string $creationKey): array
    {
        $title = GroupTitle::normalise($title);
        $memberIds = $this->resolve($creatorId, $usernames);

        // The creator plus the initial members. Deduplicated by resolved id, so naming
        // yourself, or the same person twice under two spellings, is not an error and does not
        // consume two of the five hundred places.
        $userIds = array_values(array_unique([$creatorId, ...$memberIds]));

        if (count($userIds) > MembershipTransaction::CAP) {
            throw ApiException::validation(['usernames' => ['group_full']]);
        }

        return DB::transaction(function () use ($creatorId, $title, $avatarUrl, $userIds, $creationKey) {
            $live = DB::select(
                'SELECT id FROM users WHERE id = ANY(CAST(:ids AS bigint[])) AND deleted_at IS NULL ORDER BY id FOR SHARE',
                ['ids' => '{'.implode(',', $userIds).'}'],
            );

            if (count($live) !== count($userIds)) {
                throw ApiException::validation(['usernames' => ['unknown']]);
            }

            $inserted = DB::selectOne(<<<'SQL'
                INSERT INTO conversations
                    (type, title, avatar_url, created_by, creation_key, last_message_at)
                VALUES
                    ('group', :title, :avatar, :me, :key, now())
                ON CONFLICT (created_by, creation_key) WHERE creation_key IS NOT NULL
                DO NOTHING
                RETURNING id
            SQL, [
                'title' => $title,
                'avatar' => $avatarUrl,
                'me' => $creatorId,
                'key' => $creationKey,
            ]);

            if ($inserted === null) {
                /*
                 * This key already created a group. Return it EXACTLY as it stands -- same id,
                 * same `created_at`, same title, whatever has happened to it since -- touching
                 * no participant, minting no second `group_created` and notifying nobody a
                 * second time. The retry must stay safe even if the creator has since left, so
                 * this deliberately does not filter on their participation.
                 */
                $existing = DB::selectOne(
                    'SELECT id FROM conversations WHERE created_by = :me AND creation_key = :key',
                    ['me' => $creatorId, 'key' => $creationKey],
                );

                $id = (int) $existing->id;

                return [
                    'id' => $id,
                    'created' => false,
                    'user_ids' => array_map(
                        fn (object $r) => (int) $r->user_id,
                        DB::select(
                            'SELECT user_id FROM participants WHERE conversation_id = ? AND left_at IS NULL ORDER BY user_id',
                            [$id],
                        ),
                    ),
                ];
            }

            $id = (int) $inserted->id;

            /*
             * Every participant in ONE multi-row insert, so every `joined_at` takes the
             * transaction timestamp and ties to the microsecond. The tie is the point rather
             * than an artefact: succession orders by `joined_at ASC, user_id ASC` precisely
             * because a group created with ten members produces ten identical timestamps,
             * which is what makes the second sort key load-bearing instead of theoretical.
             */
            DB::statement(<<<'SQL'
                INSERT INTO participants (conversation_id, user_id, role, joined_at, updated_at)
                SELECT :cid, u, CASE WHEN u = :me THEN 'admin' ELSE 'member' END, now(), now()
                  FROM unnest(CAST(:ids AS bigint[])) AS u
            SQL, [
                'cid' => $id,
                'me' => $creatorId,
                'ids' => '{'.implode(',', $userIds).'}',
            ]);

            /*
             * Exactly one system message, whatever the member count: a group's `seq` 1 is
             * always its creation event, so forty initial members mint one row and not forty.
             */
            $this->messages->handle($id, SystemEvent::groupCreated($creatorId, $title));

            return ['id' => $id, 'created' => true, 'user_ids' => $userIds];
        }, attempts: 1);
    }

    /**
     * Resolve initial members by username: one query, all or nothing.
     *
     * A name matching no user and a name matching a provisional account (`username IS NULL`, so
     * it matches nothing here either) fail identically and fail the whole request -- the same
     * non-disclosure rule `ConversationController::store` already applies to `peer_user_id`,
     * and the reason a partially-resolved group is never created.
     *
     * @param  list<string>  $usernames
     * @return list<int>
     */
    private function resolve(int $creatorId, array $usernames): array
    {
        // Deduplicated case-insensitively BEFORE counting, so "asha" and "Asha" in one request
        // is one member and not a resolution failure.
        $wanted = array_values(array_unique(array_map(
            fn (string $name) => mb_strtolower(trim($name), 'UTF-8'),
            $usernames,
        )));

        if ($wanted === []) {
            return [];
        }

        $found = User::query()
            ->whereIn('username', $wanted)
            ->whereNotNull('username')
            ->whereNull('deleted_at')
            ->pluck('id')
            ->map(fn ($id) => (int) $id)
            ->all();

        if (count($found) !== count($wanted)) {
            throw ApiException::validation(['usernames' => ['unknown']]);
        }

        return array_values(array_filter($found, fn (int $id) => $id !== $creatorId));
    }
}
