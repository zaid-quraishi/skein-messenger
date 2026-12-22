<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Models\Conversation;
use App\Models\Participant;
use App\Models\User;
use Illuminate\Console\Command;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;
use PDO;
use RuntimeException;

class SeedBenchmarkFixture extends Command
{
    protected $signature = 'skein:seed-benchmark-fixture
        {--conversations=200 : Conversations to create}
        {--messages=500 : Messages per conversation}
        {--email=bench@skein.example : Owner account (created if absent)}
        {--out=storage/benchmarks/skein.db : Where to write the exported SQLDelight database}
        {--sq= : Directory holding the client .sq files (defaults to ../android/...)}
        {--server-only : Seed Postgres and skip the SQLite export}';

    protected $description = 'Seed the 200x500 benchmark fixture and export a pushable SQLDelight database';

    /**
     * SQLDelight stores its schema version in `PRAGMA user_version` and refuses to open a file
     * whose version it does not recognise.
     */
    private const SQLDELIGHT_SCHEMA_VERSION = 1;

    public function handle(): int
    {
        $conversationCount = (int) $this->option('conversations');
        $messagesEach = (int) $this->option('messages');

        $owner = $this->owner();
        $this->info("Owner: {$owner->email} (id {$owner->id})");

        // One peer per conversation. conversations_dm_pair_unique permits exactly one DM per
        // ordered pair, so a smaller pool of peers would collide the moment it wrapped -- and
        // 200 conversations for one user *is* 200 peers.
        $peers = User::factory()->count($conversationCount)->create();

        $bar = $this->output->createProgressBar($conversationCount);
        $bar->start();

        $created = [];

        for ($i = 0; $i < $conversationCount; $i++) {
            $peer = $peers[$i];
            $lo = (int) min($owner->id, $peer->id);
            $hi = (int) max($owner->id, $peer->id);

            $conversation = Conversation::query()->create([
                'type' => 'dm',
                'created_by' => $owner->id,
                'dm_lo_user_id' => $lo,
                'dm_hi_user_id' => $hi,
                'last_message_at' => now(),
            ]);

            Participant::query()->insert([
                ['conversation_id' => $conversation->id, 'user_id' => $owner->id, 'role' => 'member', 'joined_at' => now()],
                ['conversation_id' => $conversation->id, 'user_id' => $peer->id, 'role' => 'member', 'joined_at' => now()],
            ]);

            $this->fill($conversation, $owner, $peer, $messagesEach, $i);

            $created[] = $conversation->id;
            $bar->advance();
        }

        $bar->finish();
        $this->newLine(2);
        $this->info(sprintf('Seeded %d conversations x %d messages.', $conversationCount, $messagesEach));

        if ($this->option('server-only')) {
            return self::SUCCESS;
        }

        $out = $this->export($owner, $created);
        $this->info("Exported client database to {$out}");
        $this->line('Push it with:');
        $this->line("  adb push {$out} /data/local/tmp/skein.db");
        $this->line('  adb shell run-as chat.skein.app.debug cp /data/local/tmp/skein.db databases/skein.db');

        return self::SUCCESS;
    }

    private function owner(): User
    {
        $email = Str::lower((string) $this->option('email'));

        return User::query()->firstOrCreate(
            ['email' => $email],
            ['username' => 'benchowner', 'display_name' => 'Benchmark Owner'],
        );
    }

    /**
     * Raw chunked inserts rather than the model: 100,000 rows through Eloquent is minutes, and
     * none of the model's behaviour is under test here.
     */
    private function fill(Conversation $conversation, User $owner, User $peer, int $count, int $index): void
    {
        $base = now()->subDays(200 - min(200, $index))->getTimestampMs();
        $rows = [];
        $lastBody = '';
        $lastSender = (int) $owner->id;
        $lastAt = null;

        for ($s = 1; $s <= $count; $s++) {
            $lastSender = $s % 2 === 0 ? (int) $owner->id : (int) $peer->id;
            $lastBody = "benchmark message {$s} in conversation {$conversation->id}";
            $lastAt = date('Y-m-d H:i:s', intdiv($base + $s * 1000, 1000));

            $rows[] = [
                'conversation_id' => $conversation->id,
                'sender_id' => $lastSender,
                'sender_device_id' => null,
                'client_id' => (string) Str::uuid(),
                'parent_message_id' => null,
                'seq' => $s,
                'rev' => $s,
                'type' => 'text',
                'body' => $lastBody,
                'created_at' => $lastAt,
            ];
        }

        foreach (array_chunk($rows, 1000) as $chunk) {
            DB::table('messages')->insert($chunk);
        }

        DB::table('conversations')->where('id', $conversation->id)->update([
            'last_seq' => $count,
            'last_rev' => $count,
            'last_message_at' => $lastAt,
            'last_message_preview' => mb_substr($lastBody, 0, 120),
            'last_message_sender_id' => $lastSender,
            'updated_at' => now(),
        ]);
    }

    /** @param  list<int>  $conversationIds */
    private function export(User $owner, array $conversationIds): string
    {
        $out = $this->absolute((string) $this->option('out'));

        if (! is_dir(dirname($out))) {
            mkdir(dirname($out), 0o775, true);
        }

        if (file_exists($out)) {
            unlink($out);
        }

        $pdo = new PDO('sqlite:'.$out, options: [PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION]);

        foreach ($this->clientDdl() as $statement) {
            $pdo->exec($statement);
        }

        $pdo->exec('PRAGMA user_version = '.self::SQLDELIGHT_SCHEMA_VERSION);
        $pdo->exec('PRAGMA journal_mode = WAL');

        $pdo->beginTransaction();

        $users = $pdo->prepare('INSERT OR REPLACE INTO user(id, username, display_name, avatar_url) VALUES (?,?,?,?)');
        foreach (User::query()->get(['id', 'username', 'display_name', 'avatar_url']) as $u) {
            $users->execute([(string) $u->id, (string) $u->username, (string) $u->display_name, $u->avatar_url]);
        }

        $conversations = $pdo->prepare(
            'INSERT INTO conversation(id, type, title, avatar_url, last_seq, last_rev, last_message_at,
                                      last_message_preview, last_message_sender_id, last_synced_rev,
                                      local_read_seq, unread_count, sort_at, draft)
             VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,NULL)'
        );
        $participants = $pdo->prepare(
            'INSERT INTO participant(conversation_id, user_id, role, joined_at, last_read_seq, last_read_at,
                                     last_delivered_seq, last_delivered_at, muted_until, pinned)
             VALUES (?,?,?,?,?,?,?,?,NULL,0)'
        );
        $messages = $pdo->prepare(
            'INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id, seq, rev,
                                 type, body, created_at, local_created_at, edited_at, deleted_at)
             VALUES (?,?,?,?,NULL,?,?,?,?,?,?,NULL,NULL)'
        );

        foreach ($conversationIds as $cid) {
            $row = DB::table('conversations')->where('id', $cid)->first();
            $at = strtotime((string) $row->last_message_at) * 1000;

            $conversations->execute([
                (string) $cid, $row->type, $row->title, $row->avatar_url,
                (int) $row->last_seq, (int) $row->last_rev, $at,
                $row->last_message_preview, (string) $row->last_message_sender_id,
                // Fully synced and fully read: the benchmark measures rendering a populated
                // chat list, not the badge arithmetic.
                (int) $row->last_rev, (int) $row->last_seq, 0, $at,
            ]);

            foreach (DB::table('participants')->where('conversation_id', $cid)->get() as $p) {
                $participants->execute([
                    (string) $cid, (string) $p->user_id, $p->role,
                    strtotime((string) $p->joined_at) * 1000,
                    (int) $row->last_seq, $at, (int) $row->last_seq, $at,
                ]);
            }

            DB::table('messages')->where('conversation_id', $cid)->orderBy('seq')
                ->chunk(2000, function ($chunk) use ($messages, $cid) {
                    foreach ($chunk as $m) {
                        $ms = strtotime((string) $m->created_at) * 1000;

                        $messages->execute([
                            // local_id is the client_id for locally-composed rows and the
                            // server id for server-minted ones. Every row here arrived from
                            // the server, so it is the server id.
                            (string) $m->id, (string) $m->id, (string) $cid, (string) $m->sender_id,
                            (int) $m->seq, (int) $m->rev, $m->type, $m->body, $ms, $ms,
                        ]);
                    }
                });
        }

        $sync = $pdo->prepare('INSERT OR REPLACE INTO sync_state(key, value) VALUES (?,?)');
        $sync->execute(['user_id', (string) $owner->id]);
        $sync->execute(['last_sync_at', (string) now()->getTimestampMs()]);

        $pdo->commit();

        return $out;
    }

    /**
     * Every CREATE statement in the client's .sq files, in file order. Reading them rather
     * than restating them is what stops the export drifting from the schema the app actually
     * opens.
     *
     * @return list<string>
     */
    private function clientDdl(): array
    {
        $dir = $this->option('sq') !== null
            ? $this->absolute((string) $this->option('sq'))
            : base_path('../android/shared/src/commonMain/sqldelight/chat/skein/db');

        if (! is_dir($dir)) {
            throw new RuntimeException("Client .sq directory not found at {$dir}. Pass --sq=<path>.");
        }

        $statements = [];

        // user before conversation before message: nothing here declares a foreign key (the
        // client runs with foreign_keys = OFF), but file order keeps a reader's mental model
        // matching the app's.
        foreach (['User', 'Conversation', 'Participant', 'Message', 'Outbox', 'SyncState'] as $name) {
            $path = $dir.DIRECTORY_SEPARATOR.$name.'.sq';

            if (! is_file($path)) {
                throw new RuntimeException("Missing {$path}");
            }

            $sql = (string) file_get_contents($path);

            // Line comments go first. One of them contains a literal semicolon ("envelope
            // `id`;"), and a statement splitter that did not know that would truncate CREATE
            // TABLE outbox halfway through its first column.
            $sql = preg_replace('/--[^\n]*/', '', $sql) ?? $sql;

            // A .sq file is DDL followed by labelled queries. Only the DDL is wanted, and
            // every DDL statement starts at column 0 with CREATE.
            preg_match_all('/^CREATE\b.*?;/ms', $sql, $matches);

            foreach ($matches[0] as $statement) {
                $statements[] = rtrim($statement);
            }
        }

        if ($statements === []) {
            throw new RuntimeException("No CREATE statements found under {$dir}.");
        }

        return $statements;
    }

    private function absolute(string $path): string
    {
        return str_starts_with($path, '/') || preg_match('/^[A-Za-z]:/', $path) === 1
            ? $path
            : base_path($path);
    }
}
