<?php

declare(strict_types=1);

namespace App\Support;

use Illuminate\Support\Facades\DB;

/** The one definition of a conversation payload. */
final class ConversationSerialiser
{
    /**
     * @param  list<int>  $conversationIds
     * @return array{conversations: list<array<string, mixed>>, users: list<array<string, mixed>>}
     */
    public function forUser(int $userId, array $conversationIds, bool $allUsers = true): array
    {
        if ($conversationIds === []) {
            return ['conversations' => [], 'users' => []];
        }

        $ids = '{'.implode(',', array_map('intval', $conversationIds)).'}';

        /*
         * The aggregate is computed for DMs too, with no `CASE` and no second statement. For a
         * DM it is a two-row scan of a table already in cache; one fewer branch in the SQL is
         * worth more than the two spare integers it puts on a DM's wire, and a uniform row
         * shape means the client models three plain ints rather than three nullable ones whose
         * nullity would encode `type` a second time.
         *
         * The MIN expression is the same one {@see GroupTicks::mins()} computes
         */
        $conversations = DB::select(<<<'SQL'
            SELECT c.id, c.type, c.title, c.avatar_url, c.disappear_seconds,
                   c.members_can_send, c.members_can_edit_info,
                   c.last_seq, c.last_rev, c.last_message_at,
                   c.last_message_preview, c.last_message_sender_id,
                   GREATEST(c.last_seq - p.last_read_seq, 0) AS unread_count,
                   p.pinned, p.muted_until, p.folder_id, p.archived_at,
                   p.marked_unread,
                   p.accepted_at,
                   p.draft, p.draft_updated_at,
                   agg.member_count, agg.min_read_seq, agg.min_delivered_seq,
                   agg.receipts_disclosed, agg.all_accepted
              FROM conversations c
              JOIN participants p
                ON p.conversation_id = c.id AND p.user_id = :me AND p.left_at IS NULL
              CROSS JOIN LATERAL (
                  SELECT count(*)::int              AS member_count,
                         min(pp.last_read_seq)      AS min_read_seq,
                         min(pp.last_delivered_seq) AS min_delivered_seq,
                         bool_and(u.read_receipts
                                  AND pp.accepted_at IS NOT NULL) AS receipts_disclosed,
                         -- The other half of the request state: `pending` is "somebody ELSE
                         -- has not accepted", and this is the only place both rows are already
                         -- in hand.
                         bool_and(pp.accepted_at IS NOT NULL) AS all_accepted
                    FROM participants pp
                    JOIN users u ON u.id = pp.user_id
                   WHERE pp.conversation_id = c.id AND pp.left_at IS NULL
              ) agg
             WHERE c.id = ANY(CAST(:ids AS bigint[]))
        SQL, ['me' => $userId, 'ids' => $ids]);

        /*
         * `AND (c.type = 'dm' OR p.user_id = :me)` is the whole narrowing. A DM returns both
         * rows exactly as today; a group returns one, whatever its size. The join to
         * `conversations` exists only to reach `c.type`.
         */
        $participants = DB::select(<<<'SQL'
            SELECT p.conversation_id, p.user_id, p.role, p.joined_at,
                   p.last_read_seq, p.last_read_at, p.last_delivered_seq, p.last_delivered_at
              FROM participants p
              JOIN conversations c ON c.id = p.conversation_id
             WHERE p.conversation_id = ANY(CAST(:ids AS bigint[])) AND p.left_at IS NULL
               AND (c.type = 'dm' OR p.user_id = :me)
             ORDER BY p.conversation_id, p.user_id
        SQL, ['ids' => $ids, 'me' => $userId]);

        $byConversation = [];
        $userIds = [];

        foreach ($participants as $row) {
            $byConversation[(int) $row->conversation_id][] = [
                'user_id' => (int) $row->user_id,
                'role' => $row->role,
                'joined_at' => self::stamp($row->joined_at),
                'last_read_seq' => (int) $row->last_read_seq,
                'last_read_at' => self::stamp($row->last_read_at),
                'last_delivered_seq' => (int) $row->last_delivered_seq,
                'last_delivered_at' => self::stamp($row->last_delivered_at),
            ];

            $userIds[(int) $row->user_id] = true;
        }

        $payload = [];

        foreach ($conversations as $row) {
            $rows = $byConversation[(int) $row->id] ?? [];

            /*
             * `member_count > 1` is what keeps SAVED MESSAGES out of this. `receipts_disclosed`
             * is `bool_and` over the conversation's live participants, and Saved Messages is a
             * DM with exactly one — the user themselves — so the aggregate degenerates to their
             * own flag and a user who turned receipts off would mask their own reading from
             * themselves.
             */
            $disclosed = (bool) $row->receipts_disclosed || (int) $row->member_count <= 1;

            $mask = [];

            if ($row->type === 'dm') {
                if (! $disclosed) {
                    $mask['last_read_seq'] = 0;
                    $mask['last_read_at'] = null;
                }

                if (! (bool) $row->all_accepted) {
                    $mask['last_delivered_seq'] = 0;
                    $mask['last_delivered_at'] = null;
                }
            }

            // Never the requester's own row: their state is theirs, on both rules, which is
            // why the exemption sits here rather than twice.
            if ($mask !== []) {
                $rows = array_map(fn (array $entry): array => $entry['user_id'] === $userId
                    ? $entry
                    : array_replace($entry, $mask), $rows);
            }

            $conversation = [
                'id' => (int) $row->id,
                'type' => $row->type,
                'title' => $row->title,
                'avatar_url' => $row->avatar_url,
                // The disappearing timer -- a conversation fact, so it rides this object and no
                // other path: the setter bumps `updated_at`, the delta pages the row, and every
                // device learns the new value with no cursor of its own.
                'disappear_seconds' => $row->disappear_seconds === null ? null : (int) $row->disappear_seconds,
                'last_seq' => (int) $row->last_seq,
                'last_rev' => (int) $row->last_rev,
                'last_message_at' => self::stamp($row->last_message_at),
                'last_message_preview' => $row->last_message_preview,
                'last_message_sender_id' => $row->last_message_sender_id === null
                    ? null
                    : (int) $row->last_message_sender_id,
                'unread_count' => (int) $row->unread_count,
                'pinned' => (bool) $row->pinned,
                'muted_until' => self::stamp($row->muted_until),
                'folder_id' => $row->folder_id === null ? null : (int) $row->folder_id,
                'archived_at' => self::stamp($row->archived_at),
                'marked_unread' => (bool) $row->marked_unread,
                ...($row->draft === null ? [] : [
                    'draft' => $row->draft,
                    'draft_updated_at' => self::stamp($row->draft_updated_at),
                ]),
                'member_count' => (int) $row->member_count,
                'min_read_seq' => $row->type === 'dm' && ! $disclosed ? 0 : (int) $row->min_read_seq,
                // Both aggregates follow their pair. A DM's minimum is taken over two rows, so
                // serving the true `min_delivered_seq` beside a masked participant entry would
                // hand back the value the mask just withheld -- the
                // contradiction-inside-one-payload the Saved Messages note above was written
                // about.
                'min_delivered_seq' => $row->type === 'dm' && ! (bool) $row->all_accepted
                    ? 0
                    : (int) $row->min_delivered_seq,
                'members_can_send' => (bool) $row->members_can_send,
                'members_can_edit_info' => (bool) $row->members_can_edit_info,
                'participants' => $rows,
            ];

            /*
             * `accepted_at IS NULL` on my row means somebody I have no tie to opened this
             * conversation and I have not answered: to me it is a REQUEST, and my client lists
             * it under Requests rather than in the chat list.
             */
            if ($row->accepted_at === null) {
                $conversation['request'] = true;
            } elseif (! (bool) $row->all_accepted) {
                $conversation['pending'] = true;
            }

            $payload[] = $conversation;
        }

        return [
            'conversations' => $payload,
            'users' => $allUsers ? $this->users(array_keys($userIds)) : [],
        ];
    }

    /**
     * @param  list<int>  $userIds
     * @return list<array<string, mixed>>
     */
    public function users(array $userIds, ?string $changedSince = null): array
    {
        if ($userIds === []) {
            return [];
        }

        // `presence_visibility` is deliberately absent from both shapes: a value stating that a
        // user hides their presence is itself the disclosure the setting prevents. Sharper on
        // this shape than on its twin, because this one serves other users --
        // `UserController`'s username and id lookups both answer through it -- so a column
        // added here reaches everybody the requester shares a conversation with. Neither may
        // `devices.last_seen_at` join this list: presence is aggregated, gated and coarsened by
        // its own read, never a user field.
        $rows = DB::select(<<<'SQL'
            SELECT id, username, display_name, avatar_url, about, deleted_at
              FROM users
             WHERE id = ANY(CAST(:ids AS bigint[]))
               AND (CAST(:since AS timestamptz) IS NULL
                    OR updated_at > CAST(:since2 AS timestamptz))
             ORDER BY id
        SQL, [
            'ids' => '{'.implode(',', array_map('intval', $userIds)).'}',
            'since' => $changedSince,
            'since2' => $changedSince,
        ]);

        return array_map(function (object $u): array {
            $identity = Present::identity($u);

            return [
                'id' => (int) $u->id,
                'username' => $identity['username'],
                'display_name' => $identity['display_name'],
                'avatar_url' => $identity['avatar_url'],
                'about' => Present::deleted($u) ? null : $u->about,
                ...(isset($identity['deleted']) ? ['deleted' => true] : []),
            ];
        }, $rows);
    }

    public static function stamp(mixed $value): ?string
    {
        return Present::stamp($value);
    }
}
