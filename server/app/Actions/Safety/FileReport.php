<?php

declare(strict_types=1);

namespace App\Actions\Safety;

use App\Exceptions\ApiException;
use App\Support\EventLog;
use Illuminate\Support\Facades\DB;

/**
 * File a report against a user, optionally naming the conversation or the message it happened
 * in.
 */
final class FileReport
{
    /**
     * The closed set. GROWN BY HAND, and the CHECK constraint in
     * `2026_09_02_100001_create_reports_table` must grow with it -- there is a test that fails
     * if only one of the two moves.
     *
     * Three, and deliberately not a taxonomy: an operator with no workflow tooling reads the
     * note anyway, and a long picker makes a reporter choose a category instead of describing
     * what happened. `other` is what keeps the set closed without making it a straitjacket.
     *
     * @var list<string>
     */
    public const REASONS = ['spam', 'harassment', 'other'];

    public const NOTE_MAX = 500;

    /**
     * Every parameter is bound exactly once, which is why the values arrive through a leading
     * CTE rather than being repeated across the predicate: PDO does not allow one named
     * placeholder to appear twice, and the alternative -- `:cid`, `:cid2`, `:cid3` -- is three
     * chances to bind a different conversation to the visibility check than to the row.
     */
    private const FILE = <<<'SQL'
        WITH named AS (
            SELECT CAST(:reporter AS bigint)  AS reporter_id,
                   CAST(:reported AS bigint)  AS reported_user_id,
                   CAST(:cid      AS bigint)  AS conversation_id,
                   CAST(:mid      AS bigint)  AS message_id,
                   CAST(:reason   AS varchar) AS reason,
                   CAST(:note     AS text)    AS note
        )
        INSERT INTO reports
               (reporter_id, reported_user_id, conversation_id, message_id, reason, note)
        SELECT n.reporter_id, n.reported_user_id, n.conversation_id, n.message_id, n.reason, n.note
          FROM named n
         WHERE n.reported_user_id <> n.reporter_id
           AND EXISTS (
               SELECT 1
                 FROM participants mine
                 JOIN participants theirs
                   ON theirs.conversation_id = mine.conversation_id
                  AND theirs.user_id = n.reported_user_id
                WHERE mine.user_id = n.reporter_id
                  AND mine.left_at IS NULL
                  AND (n.conversation_id IS NULL OR mine.conversation_id = n.conversation_id)
           )
           AND (n.message_id IS NULL OR EXISTS (
               SELECT 1
                 FROM messages m
                WHERE m.id = n.message_id
                  AND m.conversation_id = n.conversation_id
                  AND m.sender_id = n.reported_user_id
           ))
        RETURNING id
    SQL;

    /**
     * @return int the report id, which the client shows and a support
     *             conversation quotes; it is not secret and it identifies
     *             nothing about what was said
     *
     * @throws ApiException 422 validation_failed for a reason outside the set
     *                      or a note over 500 characters; 404 not_found for
     *                      every way the report can name something the
     *                      reporter cannot see -- including a self-report,
     *                      which `reports_not_self` also makes unrepresentable
     */
    public function handle(
        int $reporterId,
        int $reportedUserId,
        string $reason,
        ?int $conversationId = null,
        ?int $messageId = null,
        ?string $note = null,
    ): int {
        if (! in_array($reason, self::REASONS, true)) {
            throw ApiException::validation(['reason' => ['unsupported']]);
        }

        // `char_length` in the CHECK counts characters, so this counts characters too -- a
        // byte-counting `strlen` would refuse a 300- character Devanagari note the schema
        // would have accepted.
        if ($note !== null && mb_strlen($note) > self::NOTE_MAX) {
            throw ApiException::validation(['note' => ['too_long']]);
        }

        $row = DB::selectOne(self::FILE, [
            'reporter' => $reporterId,
            'reported' => $reportedUserId,
            'cid' => $conversationId,
            'mid' => $messageId,
            'reason' => $reason,
            'note' => $note,
        ]);

        if ($row === null) {
            throw ApiException::notFound();
        }

        $id = (int) $row->id;

        /*
         * `note` is the one field in this feature that a human typed freely, which means it can
         * contain a pasted message -- "he keeps sending me: <the message>" is the natural way
         * to describe abuse -- which means a report that logged it would put message content in
         * the log by the hand of the very feature built so the body is never needed.
         */
        EventLog::write('report.filed', ['report_id' => $id, 'reason' => $reason]);

        return $id;
    }
}
