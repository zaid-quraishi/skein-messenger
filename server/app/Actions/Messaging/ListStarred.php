<?php

declare(strict_types=1);

namespace App\Actions\Messaging;

use App\Support\MessageSerialiser;
use Illuminate\Support\Facades\DB;

/**
 * `GET /starred`'s rows: one query, no writes.
 *
 * `SearchMessages`' file with a different driving relation, deliberately down to the shape of
 * its return value -- this action's product is message rows, the `{cid, message}` wrapper is
 * the controller's, and `MessageSerialiser::rows()` is the only thing allowed to shape them.
 */
final class ListStarred
{
    /**
     * The rows, newest first.
     *
     * @return list<object>
     */
    public function handle(int $userId, ?int $cursor = null, int $limit = 30): array
    {
        // MessageSerialiser's list, not this file's -- a wire path that invents its own column
        // list is the drift that class was extracted to prevent, and a serialiser cannot emit
        // a column nobody fetched. It is a constant that never leaves that file, which is what
        // lets this heredoc interpolate at all.
        $columns = MessageSerialiser::COLUMNS;

        $sql = <<<SQL
            SELECT {$columns}
              FROM (SELECT message_id FROM message_stars WHERE user_id = CAST(:me AS bigint)) s
              JOIN messages m ON m.id = s.message_id
              JOIN participants p USING (conversation_id)
             WHERE p.user_id = CAST(:me2 AS bigint)
               AND p.left_at IS NULL
               AND m.deleted_at IS NULL
               AND (CAST(:cursor AS bigint) IS NULL OR s.message_id < CAST(:cursor AS bigint))
             ORDER BY s.message_id DESC
             LIMIT :lim
        SQL;

        return DB::select($sql, [
            'me' => $userId,
            // A second placeholder for the same value: PDO's pgsql driver does not emulate
            // prepares, so one named parameter may appear once. `ReactMessage`'s `:me` /
            // `:me2` for the same reason.
            'me2' => $userId,
            // The casts are not decoration either: `:cursor IS NULL` alone is "could not
            // determine data type of parameter" against a server that does not emulate
            // prepares.
            'cursor' => $cursor,
            'lim' => $limit,
        ]);
    }
}
