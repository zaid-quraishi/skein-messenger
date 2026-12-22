<?php

declare(strict_types=1);

namespace App\Actions\Sync;

use App\Data\SyncRequestData;
use App\Support\MessageSerialiser;
use App\Support\Present;
use Illuminate\Support\Facades\DB;

/**
 * The message delta: one query per conversation, one forward index scan on
 * `messages_conversation_rev_unique`, and no `COUNT` anywhere.
 *
 * Because the cursor is `rev` rather than `seq`, this one query returns new messages, edited
 * messages and tombstones in a single stream -- no second mutation feed, no separate query, no
 * extra index.
 */
final class FetchMessageDelta
{
    /** @return array<string, mixed> */
    public function handle(int $userId, SyncRequestData $request): array
    {
        // Served in last_message_at DESC order, so if the global row budget engages it is the
        // least recently active conversations that wait.
        $participations = DB::select(<<<'SQL'
            SELECT c.id, c.last_seq, c.last_rev
              FROM participants p
              JOIN conversations c ON c.id = p.conversation_id
             WHERE p.user_id = :me AND p.left_at IS NULL
             ORDER BY c.last_message_at DESC, c.id DESC
        SQL, ['me' => $userId]);

        $mine = [];

        foreach ($participations as $row) {
            $mine[(int) $row->id] = $row;
        }

        // A cursor naming a conversation the user does not participate in is excluded and
        // reported -- and the other cursors in the same request are still served, so one bad
        // cursor does not cost a whole sync.
        $dropped = array_values(array_diff(array_keys($request->cursors), array_keys($mine)));

        $budget = (int) config('skein.sync.response_row_budget');
        $spent = 0;

        $batches = [];
        $deferred = [];

        foreach ($mine as $cid => $conversation) {
            if ($deferred !== []) {
                $deferred[] = $cid;

                continue;
            }

            $sinceRev = $request->cursors[$cid] ?? 0;

            $batch = $this->batch((int) $cid, $sinceRev, $request->limit, $conversation);
            $rows = count($batch['messages']);

            if ($spent > 0 && $spent + $rows > $budget) {
                $deferred[] = $cid;

                continue;
            }

            $spent += $rows;
            $batches[] = $batch;
        }

        return [
            'server_time' => Present::stamp(DB::selectOne('SELECT now() AS t')->t),
            'batches' => $batches,
            'deferred' => $deferred,
            'dropped' => $dropped,
        ];
    }

    /** @return array<string, mixed> */
    private function batch(int $cid, int $sinceRev, int $limit, object $conversation): array
    {
        // The column list is MessageSerialiser's, not this file's: it and FanOutMessage held
        // two identical hand-written lists that nothing kept in agreement, and a serialiser
        // cannot emit a column nobody fetched.
        $columns = MessageSerialiser::COLUMNS;

        // limit + 1: the extra row is how has_more is computed without a COUNT.
        $rows = DB::select(<<<SQL
            SELECT {$columns}
              FROM messages
             WHERE conversation_id = :cid AND rev > :since_rev
             ORDER BY rev
             LIMIT :lim
        SQL, ['cid' => $cid, 'since_rev' => $sinceRev, 'lim' => $limit + 1]);

        $hasMore = count($rows) > $limit;

        if ($hasMore) {
            $rows = array_slice($rows, 0, $limit);
        }

        /*
         * Through MessageSerialiser, not hand-built here: this array and FanOutMessage's were
         * identical, built from identical SELECTs, with nothing keeping them in agreement. The
         * serialiser also does the attachment join ONCE for the whole batch -- one `WHERE
         * message_id = ANY(:ids)`, never one query per row, on a path that runs on cold start,
         * on subscribe, on every foreground and on every push wake with up to 200 rows in
         * hand.
         */
        $messages = MessageSerialiser::rows($rows);

        /*
         * `last_rev` is the highest rev present when the batch is non-empty and the
         * conversation's own frontier when it is empty. That makes an empty batch terminal and
         * every non-empty batch strictly advance the cursor -- the two properties the
         * pagination loop needs to be guaranteed to finish.
         *
         * `last_seq` rides along as the display frontier, needed for the unread count and for
         * clamping a watermark advance.
         */
        return [
            'cid' => $cid,
            'messages' => $messages,
            'last_rev' => $messages === []
                ? (int) $conversation->last_rev
                : (int) $messages[count($messages) - 1]['rev'],
            'last_seq' => (int) $conversation->last_seq,
            'has_more' => $hasMore,
        ];
    }
}
