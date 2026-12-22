<?php

declare(strict_types=1);

namespace App\Actions\Search;

use App\Support\MessageSerialiser;
use Illuminate\Support\Facades\DB;

/** Full-text search over the caller's own conversations. One query, no writes. */
final class SearchMessages
{
    /**
     * The rows, newest first. Serialisation and the `{cid, message}` wrapper are the
     * controller's: this action's product is message rows, and `MessageSerialiser::rows()` is
     * the only thing allowed to shape them.
     *
     * Named arguments rather than a `SearchRequestData`: there is exactly one caller and the
     * DTO would be a pure pass-through struct. `SyncRequestData` earns its keep by deriving a
     * cursor map from a request body; there is nothing to derive here.
     *
     * @return list<object>
     */
    public function handle(
        int $userId,
        string $tsQuery,
        ?int $conversationId = null,
        ?int $fromUserId = null,
        ?string $after = null,
        ?string $before = null,
        bool $hasLink = false,
        ?int $cursor = null,
        int $limit = 30,
    ): array {
        [$sql, $bindings] = $this->query(
            userId: $userId,
            tsQuery: $tsQuery,
            conversationId: $conversationId,
            fromUserId: $fromUserId,
            after: $after,
            before: $before,
            hasLink: $hasLink,
            cursor: $cursor,
            limit: $limit,
        );

        return DB::select($sql, $bindings);
    }

    /**
     * The statement and its bindings, without executing them.
     *
     * Public so `SearchIndexUsageTest` can `EXPLAIN` the query the endpoint actually runs
     * rather than a copy of it that would go on passing after somebody "tidied" the
     * `to_tsvector` expression in here. It is a builder, not a test hook: `handle()` is its
     * only other caller and has no second source of SQL.
     *
     * @return array{0: string, 1: array<string, mixed>}
     */
    public function query(
        int $userId,
        string $tsQuery,
        ?int $conversationId = null,
        ?int $fromUserId = null,
        ?string $after = null,
        ?string $before = null,
        bool $hasLink = false,
        ?int $cursor = null,
        int $limit = 30,
    ): array {
        // MessageSerialiser's list, not this file's -- a wire path that invents its own column
        // list is the drift that class was extracted to prevent, and a serialiser cannot emit
        // a column nobody fetched.
        $columns = MessageSerialiser::COLUMNS;

        $sql = <<<SQL
            SELECT {$columns}
              FROM messages m
              JOIN participants p USING (conversation_id)
             WHERE p.user_id = CAST(:me AS bigint)
               AND p.left_at IS NULL
               AND m.deleted_at IS NULL
               AND m.type <> 'system'
               AND to_tsvector('simple', m.body) @@ to_tsquery('simple', :tsq)
               AND (CAST(:cid AS bigint) IS NULL OR m.conversation_id = CAST(:cid AS bigint))
               AND (CAST(:sender AS bigint) IS NULL OR m.sender_id = CAST(:sender AS bigint))
               AND (CAST(:after AS timestamptz) IS NULL OR m.created_at >= CAST(:after AS timestamptz))
               AND (CAST(:before AS timestamptz) IS NULL OR m.created_at < CAST(:before AS timestamptz))
               AND (NOT CAST(:has_link AS boolean) OR m.body ~* 'https?://')
               AND (CAST(:cursor AS bigint) IS NULL OR m.id < CAST(:cursor AS bigint))
             ORDER BY m.id DESC
             LIMIT :lim
        SQL;

        return [$sql, [
            'me' => $userId,
            'tsq' => $tsQuery,
            'cid' => $conversationId,
            'sender' => $fromUserId,
            'after' => $after,
            'before' => $before,
            // A STRING, not a PHP bool: Laravel binds a non-int as PDO::PARAM_STR, so `false`
            // would reach Postgres as '' and `CAST('' AS boolean)` raises 22P02. '1'/'0' are
            // the two literals Postgres accepts.
            'has_link' => $hasLink ? '1' : '0',
            'cursor' => $cursor,
            'lim' => $limit,
        ]];
    }
}
