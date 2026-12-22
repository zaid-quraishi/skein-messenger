<?php

declare(strict_types=1);

namespace Tests\Concurrency;

use Illuminate\Support\Facades\DB;
use PHPUnit\Framework\Assert;

final class Invariants
{
    public static function assertContiguous(int $conversationId, ?int $expectedRows = null): void
    {
        $stats = DB::selectOne(<<<'SQL'
            SELECT count(*)                              AS rows,
                   coalesce(max(seq), 0)                 AS max_seq,
                   coalesce(min(seq), 0)                 AS min_seq,
                   count(DISTINCT seq)                   AS distinct_seq,
                   count(*) FILTER (WHERE client_id IS NOT NULL)                   AS client_sends,
                   count(DISTINCT (sender_id, client_id))
                       FILTER (WHERE client_id IS NOT NULL)                        AS distinct_sends
              FROM messages
             WHERE conversation_id = ?
        SQL, [$conversationId]);

        $lastSeq = (int) DB::scalar('SELECT last_seq FROM conversations WHERE id = ?', [$conversationId]);

        $rows = (int) $stats->rows;

        Assert::assertSame(1, (int) $stats->min_seq, 'seq must start at 1');
        Assert::assertSame($rows, (int) $stats->max_seq, 'gap or overshoot: rows != max(seq)');
        Assert::assertSame($rows, (int) $stats->distinct_seq, 'duplicate seq');
        Assert::assertSame(
            (int) $stats->client_sends,
            (int) $stats->distinct_sends,
            'duplicate (sender_id, client_id)',
        );
        Assert::assertSame($rows, $lastSeq, 'conversations.last_seq disagrees with the rows');

        if ($expectedRows !== null) {
            Assert::assertSame($expectedRows, $rows, 'unexpected message count');
        }
    }

    /**
     * The denormalisation check. `last_message_*` must equal the newest message by seq,
     * evaluated in one statement so it cannot observe a torn state.
     *
     * The defect this catches is denormalised columns written outside the send transaction --
     * from a model event or a queued job. It is invisible serially, and the user-visible
     * symptom is a chat-list preview that is permanently one message stale.
     */
    public static function assertDenormalisedRowMatchesNewestMessage(
        int $conversationId,
        string $expectedPreviewSql = 'left(m.body, 120)',
    ): void {
        /*
         * `$expectedPreviewSql` is the one thing that differs by message type: a text preview
         * is the body, and a media or voice preview is the kind's marker, which is not
         * derivable from `messages` alone. It is a caller-supplied SQL fragment rather than a
         * value because the whole point of this assertion is that it is evaluated in one
         * statement, so it cannot observe a torn state. Callers are this suite only.
         */
        $consistent = DB::selectOne(<<<SQL
            SELECT (c.last_message_at, c.last_message_preview, c.last_message_sender_id)
                 = (m.created_at,      {$expectedPreviewSql},  m.sender_id) AS ok,
                   c.last_message_preview AS stored_preview,
                   {$expectedPreviewSql}  AS expected_preview,
                   c.last_message_sender_id AS stored_sender,
                   m.sender_id            AS expected_sender,
                   m.seq                  AS newest_seq
              FROM conversations c
              JOIN LATERAL (
                    SELECT * FROM messages
                     WHERE conversation_id = c.id
                     ORDER BY seq DESC
                     LIMIT 1
                   ) m ON true
             WHERE c.id = ?
        SQL, [$conversationId]);

        Assert::assertNotNull($consistent, 'conversation has no messages to compare against');

        Assert::assertTrue(
            (bool) $consistent->ok,
            sprintf(
                'chat-list denormalisation is stale at seq %d: preview %s != %s, sender %s != %s',
                (int) $consistent->newest_seq,
                var_export($consistent->stored_preview, true),
                var_export($consistent->expected_preview, true),
                var_export($consistent->stored_sender, true),
                var_export($consistent->expected_sender, true),
            )
        );
    }

    /**
     * Deadlocks detected by this database, cluster-maintained.
     *
     * Read as a before/after delta rather than grepped out of the server log: the counter is
     * always available, needs no particular `log_min_messages`, no container access and no log
     * path, and reports exactly the same fact. `assertNoDeadlocks()` still surfaces the log
     * lines when it can reach them, because the log carries the *statements involved* and the
     * counter does not.
     */
    public static function deadlockCount(): int
    {
        return (int) DB::scalar(
            'SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()'
        );
    }

    public static function assertNoDeadlocks(int $before, ?string $container = null): void
    {
        $after = self::deadlockCount();
        $detail = '';

        if ($after > $before && $container !== null) {
            $log = @shell_exec("docker logs --tail 400 {$container} 2>&1") ?: '';
            $lines = array_filter(
                explode("\n", $log),
                fn (string $l) => str_contains($l, 'deadlock detected') || str_contains($l, '40P01')
            );

            $detail = $lines === [] ? '' : "\n".implode("\n", array_slice($lines, -20));
        }

        Assert::assertSame(
            $before,
            $after,
            sprintf('%d deadlock(s) during the run (SQLSTATE 40P01)%s', $after - $before, $detail)
        );
    }

    /** @param  array<string, mixed>  $extra */
    public static function recordThroughput(string $variant, int $messages, float $seconds, array $extra = []): string
    {
        $path = storage_path('benchmarks/seq-throughput.json');

        if (! is_dir(dirname($path))) {
            mkdir(dirname($path), 0o775, true);
        }

        $existing = is_file($path)
            ? (json_decode((string) file_get_contents($path), true) ?: [])
            : [];

        $existing[$variant] = array_merge([
            'scale' => sprintf('%dx%d', (int) (getenv('SKEIN_CONCURRENCY_SENDERS') ?: 8), (int) (getenv('SKEIN_CONCURRENCY_PER_SENDER') ?: 250)),
            'messages' => $messages,
            'seconds' => round($seconds, 3),
            'messages_per_second' => $seconds > 0 ? round($messages / $seconds, 1) : null,
            'recorded_at' => now()->toIso8601String(),
            'postgres' => DB::scalar('SHOW server_version'),
        ], $extra);

        file_put_contents($path, json_encode($existing, JSON_PRETTY_PRINT | JSON_UNESCAPED_SLASHES)."\n");

        return $path;
    }
}
