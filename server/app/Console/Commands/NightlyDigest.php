<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Support\EventLog;
use Illuminate\Console\Command;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Redis;
use Throwable;

class NightlyDigest extends Command
{
    protected $signature = 'skein:digest {--hours=24 : Window to report on} {--json : Emit JSON instead of a line}';

    protected $description = 'One-line nightly operational digest';

    public function handle(): int
    {
        $hours = (int) $this->option('hours');
        $since = now()->subHours($hours);

        $metrics = array_merge(
            $this->messaging($since),
            $this->push($since),
            $this->invariants(),
            $this->queues(),
            $this->database(),
            $this->sockets(),
            $this->host(),
        );

        EventLog::write('digest', $metrics);

        if ($this->option('json')) {
            $this->line(json_encode($metrics, JSON_THROW_ON_ERROR));

            return self::SUCCESS;
        }

        $this->line($this->oneLine($metrics, $hours));

        return self::SUCCESS;
    }

    /** @return array<string, mixed> */
    private function messaging(\DateTimeInterface $since): array
    {
        $row = DB::selectOne(
            'SELECT count(*) AS sent, count(*) FILTER (WHERE edited_at IS NOT NULL) AS edited,
                    count(*) FILTER (WHERE deleted_at IS NOT NULL) AS deleted
               FROM messages WHERE created_at >= ?',
            [$since]
        );

        return [
            'messages_sent' => (int) $row->sent,
            'messages_edited' => (int) $row->edited,
            'messages_deleted' => (int) $row->deleted,
            'ack_rtt_note' => 'client-side; see outbox.acked in device logs and problem reports',
        ];
    }

    /** @return array<string, mixed> */
    private function push(\DateTimeInterface $since): array
    {
        return [
            'devices_active' => (int) DB::scalar('SELECT count(*) FROM devices WHERE revoked_at IS NULL'),
            // A device with no push token either never registered one or had it cleared by an
            // FCM UNREGISTERED response. Either way it is a device that silently receives no
            // notifications.
            'devices_without_push_token' => (int) DB::scalar(
                'SELECT count(*) FROM devices WHERE revoked_at IS NULL AND push_token IS NULL'
            ),
            'devices_socket_connected' => (int) DB::scalar(
                'SELECT count(*) FROM devices WHERE revoked_at IS NULL AND socket_connected_at IS NOT NULL'
            ),
            'devices_seen_in_window' => (int) DB::scalar(
                'SELECT count(*) FROM devices WHERE last_seen_at >= ?',
                [$since]
            ),
        ];
    }

    /** @return array<string, int> */
    private function invariants(): array
    {
        return [
            'invariant_last_seq_mismatch' => (int) DB::scalar(<<<'SQL'
                SELECT count(*) FROM conversations c
                 WHERE c.last_seq <> coalesce((SELECT max(seq) FROM messages WHERE conversation_id = c.id), 0)
            SQL),
            'invariant_seq_gap' => (int) DB::scalar(<<<'SQL'
                SELECT count(*) FROM (
                    SELECT conversation_id FROM messages
                     GROUP BY conversation_id
                    HAVING count(*) <> max(seq) OR min(seq) <> 1
                ) g
            SQL),
        ];
    }

    /** @return array<string, mixed> */
    private function queues(): array
    {
        $failed = (int) DB::scalar('SELECT count(*) FROM failed_jobs');

        $depths = [];

        foreach (['fanout', 'push', 'mail', 'default'] as $queue) {
            try {
                $depths[$queue] = (int) Redis::connection('default')->client()->llen("queues:{$queue}");
            } catch (Throwable) {
                $depths[$queue] = -1; // Redis unreachable; the digest still prints.
            }
        }

        return ['failed_jobs' => $failed, 'queue_depth' => $depths];
    }

    /** @return array<string, mixed> */
    private function database(): array
    {
        $stats = DB::selectOne(
            'SELECT deadlocks, numbackends, xact_rollback FROM pg_stat_database WHERE datname = current_database()'
        );

        $longest = DB::scalar(
            "SELECT coalesce(max(extract(epoch FROM now() - xact_start)), 0)
               FROM pg_stat_activity
              WHERE datname = current_database() AND xact_start IS NOT NULL AND state <> 'idle'"
        );

        return [
            'pg_deadlocks_total' => (int) $stats->deadlocks,
            'pg_connections' => (int) $stats->numbackends,
            'pg_max_connections' => (int) DB::scalar("SELECT setting::int FROM pg_settings WHERE name = 'max_connections'"),
            'pg_rollbacks_total' => (int) $stats->xact_rollback,
            'pg_longest_transaction_seconds' => round((float) $longest, 1),
            'pg_database_size' => DB::scalar('SELECT pg_size_pretty(pg_database_size(current_database()))'),
        ];
    }

    /**
     * The 1024 ceiling has to be visible before it is breached, not after -- stream_select
     * refuses connections silently while /up keeps answering.
     *
     * @return array<string, mixed>
     */
    private function sockets(): array
    {
        $open = null;

        if (is_dir('/proc/self/fd')) {
            $open = max(0, count((array) scandir('/proc/self/fd')) - 2);
        }

        return [
            'open_file_descriptors' => $open,
            'fd_soft_limit' => function_exists('posix_getrlimit')
                ? (posix_getrlimit()['soft openfiles'] ?? null)
                : null,
        ];
    }

    /**
     * The neighbours' health is your health: this is a shared box with forty tenants, and a
     * host that is out of disk or deep into swap will take Skein down regardless of how well
     * Skein is behaving.
     *
     * @return array<string, mixed>
     */
    private function host(): array
    {
        $disk = @disk_free_space('/');
        $total = @disk_total_space('/');

        $memory = ['total_kb' => null, 'available_kb' => null, 'swap_used_kb' => null];

        if (is_readable('/proc/meminfo')) {
            $info = [];

            foreach (explode("\n", (string) file_get_contents('/proc/meminfo')) as $line) {
                if (preg_match('/^(\w+):\s+(\d+)/', $line, $m) === 1) {
                    $info[$m[1]] = (int) $m[2];
                }
            }

            $memory = [
                'total_kb' => $info['MemTotal'] ?? null,
                'available_kb' => $info['MemAvailable'] ?? null,
                'swap_used_kb' => isset($info['SwapTotal'], $info['SwapFree'])
                    ? $info['SwapTotal'] - $info['SwapFree']
                    : null,
            ];
        }

        return [
            'disk_free_gb' => $disk === false ? null : round($disk / 1024 ** 3, 1),
            'disk_total_gb' => $total === false ? null : round($total / 1024 ** 3, 1),
            'memory' => $memory,
        ];
    }

    /** @param array<string, mixed> $m */
    private function oneLine(array $m, int $hours): string
    {
        return sprintf(
            '[%dh] sent=%d edited=%d deleted=%d | devices=%d (no-token=%d, socket=%d) | '.
            'invariants: mismatch=%d gap=%d | failed_jobs=%d queues=%s | '.
            'pg: conns=%d/%d deadlocks=%d longest_tx=%ss size=%s | fds=%s/%s | disk_free=%sGB swap_used=%sMB',
            $hours,
            $m['messages_sent'], $m['messages_edited'], $m['messages_deleted'],
            $m['devices_active'], $m['devices_without_push_token'], $m['devices_socket_connected'],
            $m['invariant_last_seq_mismatch'], $m['invariant_seq_gap'],
            $m['failed_jobs'], json_encode($m['queue_depth']),
            $m['pg_connections'], $m['pg_max_connections'], $m['pg_deadlocks_total'],
            $m['pg_longest_transaction_seconds'], $m['pg_database_size'],
            $m['open_file_descriptors'] ?? '?', $m['fd_soft_limit'] ?? '?',
            $m['disk_free_gb'] ?? '?',
            $m['memory']['swap_used_kb'] === null ? '?' : round($m['memory']['swap_used_kb'] / 1024),
        );
    }
}
