<?php

declare(strict_types=1);

use App\Models\Conversation;
use App\Models\Message;
use Illuminate\Support\Facades\Artisan;

/*
 * skein:seed-benchmark-fixture
 *
 * Run small here. The real invocation is 200 x 500 and takes a couple of minutes; what needs
 * asserting is that the two artefacts agree and that the exported file is one SQLDelight will
 * actually open.
 */

it('seeds the server fixture and exports a client database SQLDelight can open', function () {
    $out = storage_path('framework/testing/bench-'.uniqid().'.db');

    $exit = Artisan::call('skein:seed-benchmark-fixture', [
        '--conversations' => 4,
        '--messages' => 7,
        '--email' => 'bench-test@skein.example',
        '--out' => $out,
    ]);

    expect($exit)->toBe(0);
    expect(Conversation::query()->count())->toBe(4);
    expect(Message::query()->count())->toBe(28);
    expect(file_exists($out))->toBeTrue();

    $client = new PDO('sqlite:'.$out, options: [PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION]);

    expect((int) $client->query('PRAGMA user_version')->fetchColumn())->toBe(1);

    $tables = $client->query("select name from sqlite_master where type='table' and name not like 'sqlite_%'")
        ->fetchAll(PDO::FETCH_COLUMN);

    expect($tables)->toContain('user', 'conversation', 'participant', 'message', 'outbox', 'sync_state');

    // The expression index the render query depends on. If the DDL parser ever stops picking
    // up CREATE INDEX statements, the app opens a database whose chat list re-sorts every
    // conversation on every Flow emission -- and the benchmark would measure that as a product
    // regression.
    $indexes = $client->query("select name from sqlite_master where type='index'")->fetchAll(PDO::FETCH_COLUMN);
    expect($indexes)->toContain('message_render', 'conversation_chat_list', 'message_conv_seq');

    expect((int) $client->query('select count(*) from conversation')->fetchColumn())->toBe(4);
    expect((int) $client->query('select count(*) from message')->fetchColumn())->toBe(28);

    // Fully synced and fully read: the benchmark measures rendering a populated chat list, and
    // a fixture with pending sync work would measure sync too.
    $rows = $client->query('select last_seq, last_rev, last_synced_rev, local_read_seq, unread_count from conversation')
        ->fetchAll(PDO::FETCH_ASSOC);

    foreach ($rows as $row) {
        expect((int) $row['last_synced_rev'])->toBe((int) $row['last_rev']);
        expect((int) $row['local_read_seq'])->toBe((int) $row['last_seq']);
        expect((int) $row['unread_count'])->toBe(0);
    }

    // Timestamps are epoch-millis integers, never formatted strings.
    $at = $client->query('select created_at, local_created_at from message limit 1')->fetch(PDO::FETCH_ASSOC);
    expect($at['created_at'])->toBeInt()->toBeGreaterThan(1_000_000_000_000);
    expect($at['local_created_at'])->toBeInt();

    unset($client);
    @unlink($out);
});

it('fails loudly rather than exporting a stale schema when the client .sq files are missing', function () {
    $exit = Artisan::call('skein:seed-benchmark-fixture', [
        '--conversations' => 1,
        '--messages' => 1,
        '--email' => 'bench-missing@skein.example',
        '--out' => storage_path('framework/testing/never.db'),
        '--sq' => storage_path('framework/testing/no-such-directory'),
    ]);
})->throws(RuntimeException::class);
