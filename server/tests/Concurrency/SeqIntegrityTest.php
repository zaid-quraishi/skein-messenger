<?php

declare(strict_types=1);

use App\Console\Commands\BurstSend;
use App\Models\Attachment;
use App\Models\Conversation;
use App\Models\Message;
use App\Models\Participant;
use App\Models\User;
use Illuminate\Contracts\Process\ProcessResult;
use Illuminate\Foundation\Testing\DatabaseTruncation;
use Illuminate\Process\Pool;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Process;
use Tests\Concurrency\Invariants;
use Tests\TestCase;

/*
 * The concurrency test
 *
 * Run it explicitly -- it is excluded from the default suite by `defaultTestSuite` in
 * phpunit.xml, and from --parallel by the same mechanism:
 *
 * php artisan test --testsuite=Concurrency
 */

uses(TestCase::class, DatabaseTruncation::class);

define('SENDERS', (int) (getenv('SKEIN_CONCURRENCY_SENDERS') ?: 8));
define('PER_SENDER', (int) (getenv('SKEIN_CONCURRENCY_PER_SENDER') ?: 250));

/**
 * The child processes read config from the environment, not from phpunit.xml -- they are
 * separate PHP processes and never see it. Handing them the test connection explicitly is what
 * points them at the same committed database this test is asserting against.
 *
 * @return array<string, string>
 */
function childEnv(): array
{
    $c = config('database.connections.pgsql');

    return [
        'APP_ENV' => 'testing',
        'DB_CONNECTION' => 'pgsql',
        'DB_HOST' => (string) $c['host'],
        'DB_PORT' => (string) $c['port'],
        'DB_DATABASE' => (string) $c['database'],
        'DB_USERNAME' => (string) $c['username'],
        'DB_PASSWORD' => (string) $c['password'],
        'DB_URL' => '',
        // Nothing in a burst may enqueue work: the run is about the send transaction, and a
        // Redis round trip per message would measure Redis.
        'QUEUE_CONNECTION' => 'sync',
        'CACHE_STORE' => 'array',
        'BROADCAST_CONNECTION' => 'null',
        'SESSION_DRIVER' => 'array',
        'MAIL_MAILER' => 'array',
        'TELESCOPE_ENABLED' => 'false',
        'PULSE_ENABLED' => 'false',
        'NIGHTWATCH_ENABLED' => 'false',
    ];
}

/**
 * One conversation, SENDERS participants, all committed before any child starts.
 *
 * @return array{conversation: Conversation, senders: list<int>}
 */
function arena(): array
{
    $users = User::factory()->count(SENDERS)->create();
    $owner = $users->first();

    $conversation = Conversation::query()->create([
        'type' => 'dm',
        'created_by' => $owner->id,
        'dm_lo_user_id' => $owner->id,
        'dm_hi_user_id' => $owner->id,
        'last_message_at' => now(),
    ]);

    // Every sender is a participant, or the send transaction's EXISTS clause matches nothing
    // and all 2000 sends 404 -- which would look like a concurrency failure and be a fixture
    // failure.
    Participant::query()->insert($users->map(fn (User $u) => [
        'conversation_id' => $conversation->id,
        'user_id' => $u->id,
        'role' => 'member',
        'joined_at' => now(),
    ])->all());

    return [
        'conversation' => $conversation,
        'senders' => $users->map(fn (User $u) => (int) $u->id)->all(),
    ];
}

/**
 * @param  list<array<int, string>>  $commands  argv arrays, one per process
 * @return array{results: list<ProcessResult>, seconds: float}
 */
function runConcurrently(array $commands): array
{
    $env = childEnv();
    $started = microtime(true);

    $results = Process::concurrently(function (Pool $pool) use ($commands, $env) {
        foreach ($commands as $command) {
            // Timeout is per pooled process, not on the factory: 2000 serialised sends against
            // a cold connection pool is comfortably under this, and a hang here means the row
            // lock is not being released.
            $pool->timeout(600)->env($env)->path(base_path())->command($command);
        }
    });

    return ['results' => $results->collect()->all(), 'seconds' => microtime(true) - $started];
}

beforeEach(function () {
    // A cached config file makes every child ignore the environment handed to it and connect
    // to whatever was baked in -- most likely the development database. Fail here rather than
    // truncating the wrong database.
    expect(file_exists(base_path('bootstrap/cache/config.php')))
        ->toBeFalse('Run `php artisan config:clear` first: a cached config would send the child processes at the wrong database.');
});

/* Variant 1 -- 8 x 250 distinct sends into one conversation */

it('allocates a contiguous gapless seq under 8 concurrent senders', function () {
    ['conversation' => $conversation, 'senders' => $senders] = arena();

    $deadlocksBefore = Invariants::deadlockCount();

    ['results' => $results, 'seconds' => $seconds] = runConcurrently(
        array_map(fn (int $senderId, int $i) => [
            PHP_BINARY, 'artisan', 'skein:burst-send',
            '--conversation='.$conversation->id,
            '--sender='.$senderId,
            '--count='.PER_SENDER,
            '--client-id-prefix=distinct-'.$i,
        ], $senders, array_keys($senders))
    );

    foreach ($results as $i => $result) {
        expect($result->successful())->toBeTrue(
            "sender {$i} exited {$result->exitCode()}:\n".$result->output()."\n".$result->errorOutput()
        );
    }

    $total = SENDERS * PER_SENDER;

    Invariants::assertContiguous((int) $conversation->id, $total);
    Invariants::assertDenormalisedRowMatchesNewestMessage((int) $conversation->id);
    Invariants::assertNoDeadlocks($deadlocksBefore, 'skein-test-postgres');

    // No ack may claim to be a dedupe hit: every client_id in this variant is unique, so a `1`
    // in the deduped column would mean the probe matched something it should not have.
    foreach ($results as $result) {
        expect($result->output())->not->toContain("\t1\n");
    }

    // rev tracks seq exactly here: this variant performs no edits and no deletes, so every
    // allocation moved both counters by one.
    $conversation->refresh();
    expect((int) $conversation->last_rev)->toBe($total);

    $path = Invariants::recordThroughput('distinct', $total, $seconds, [
        'senders' => SENDERS,
        'per_sender' => PER_SENDER,
    ]);

    fwrite(STDERR, sprintf(
        "\n  %d messages in %.2fs = %.0f msg/s into one conversation -> %s\n",
        $total, $seconds, $total / $seconds, $path
    ));
});

/*
 * Variant 2 -- all 8 processes replay the same 250 client_ids
 *
 * Without this, "a dedupe hit returns the original ack; retry is always free" is a claim rather
 * than a property.
 */

it('collapses eight replays of the same 250 client_ids to exactly 250 messages', function () {
    ['conversation' => $conversation, 'senders' => $senders] = arena();

    // One sender, eight processes. The dedupe rule is keyed on (sender_id, client_id), so
    // replaying under different senders would be eight distinct sends by definition and would
    // test nothing.
    $sender = $senders[0];
    $deadlocksBefore = Invariants::deadlockCount();

    ['results' => $results, 'seconds' => $seconds] = runConcurrently(
        array_fill(0, SENDERS, [
            PHP_BINARY, 'artisan', 'skein:burst-send',
            '--conversation='.$conversation->id,
            '--sender='.$sender,
            '--count='.PER_SENDER,
            '--client-id-prefix=replayed',
        ])
    );

    foreach ($results as $i => $result) {
        expect($result->successful())->toBeTrue(
            "process {$i} exited {$result->exitCode()}:\n".$result->output()."\n".$result->errorOutput()
        );
    }

    Invariants::assertContiguous((int) $conversation->id, PER_SENDER);
    Invariants::assertDenormalisedRowMatchesNewestMessage((int) $conversation->id);
    Invariants::assertNoDeadlocks($deadlocksBefore, 'skein-test-postgres');

    // Every process must have been handed an identical message_id / seq / rev / created_at for
    // a given client_id -- whether it won the race, lost it to the 23505 recovery, or hit the
    // probe long after the fact.
    $acks = [];

    foreach ($results as $processIndex => $result) {
        foreach (explode("\n", str_replace("\r", '', $result->output())) as $line) {
            if (! str_starts_with($line, 'ACK')) {
                continue;
            }

            [, $clientId, $messageId, $seq, $rev, $createdAt] = explode("\t", $line);
            $ack = [$messageId, $seq, $rev, $createdAt];

            if (isset($acks[$clientId])) {
                expect($ack)->toBe(
                    $acks[$clientId],
                    "process {$processIndex} was handed a different ack for {$clientId}"
                );
            }

            $acks[$clientId] = $ack;
        }
    }

    expect($acks)->toHaveCount(PER_SENDER);

    // And those are exactly the ids the burst mints, so no process silently sent fewer than it
    // claimed.
    foreach (array_keys($acks) as $clientId) {
        expect($clientId)->toBeIn(array_map(
            fn (int $i) => BurstSend::clientId('replayed', $i),
            range(1, PER_SENDER)
        ));
    }

    $stored = Message::query()
        ->where('conversation_id', $conversation->id)
        ->pluck('seq', 'client_id')
        ->map(fn ($seq) => (int) $seq);

    foreach ($acks as $clientId => [, $seq]) {
        expect($stored[$clientId] ?? null)->toBe((int) $seq, "ack seq for {$clientId} is not what was stored");
    }

    Invariants::recordThroughput('replayed', SENDERS * PER_SENDER, $seconds, [
        'senders' => SENDERS,
        'per_sender' => PER_SENDER,
        'distinct_messages' => PER_SENDER,
    ]);
});

it('leaves every sender watermark clamped at or below the conversation frontier', function () {
    ['conversation' => $conversation, 'senders' => $senders] = arena();

    ['results' => $results] = runConcurrently(
        array_map(fn (int $senderId, int $i) => [
            PHP_BINARY, 'artisan', 'skein:burst-send',
            '--conversation='.$conversation->id,
            '--sender='.$senderId,
            '--count=40',
            '--client-id-prefix=wm-'.$i,
        ], $senders, array_keys($senders))
    );

    foreach ($results as $result) {
        expect($result->successful())->toBeTrue($result->errorOutput());
    }

    $conversation->refresh();

    $rows = DB::select(
        'SELECT user_id, last_read_seq, last_delivered_seq FROM participants WHERE conversation_id = ?',
        [$conversation->id]
    );

    foreach ($rows as $row) {
        expect((int) $row->last_read_seq)->toBeLessThanOrEqual((int) $conversation->last_seq);
        // participants_read_implies_delivered, asserted rather than assumed.
        expect((int) $row->last_delivered_seq)->toBeGreaterThanOrEqual((int) $row->last_read_seq);
    }

    Invariants::assertContiguous((int) $conversation->id, SENDERS * 40);
});

/*
 * Media sends, concurrently
 *
 * The send transaction gained a fourth table.
 */

it('allocates contiguous seq under concurrent media sends with no deadlock', function () {
    ['conversation' => $conversation, 'senders' => $senders] = arena();

    $perSender = (int) (getenv('SKEIN_CONCURRENCY_MEDIA_PER_SENDER') ?: 25);

    // Each sender gets its OWN attachments: an attachment binds once for its entire life, so
    // sharing them would make this a race test rather than a throughput test, and
    // `BindingRaceTest` is already that.
    $attachments = [];

    foreach ($senders as $senderId) {
        $attachments[$senderId] = Attachment::factory()
            ->count($perSender)
            ->image()
            ->create(['uploader_id' => $senderId])
            ->map(fn (Attachment $a) => (int) $a->id)
            ->implode(',');
    }

    $deadlocksBefore = Invariants::deadlockCount();

    ['results' => $results] = runConcurrently(
        array_map(fn (int $senderId, int $i) => [
            PHP_BINARY, 'artisan', 'skein:burst-send',
            '--conversation='.$conversation->id,
            '--sender='.$senderId,
            '--count='.$perSender,
            '--type=media',
            '--attachment-ids='.$attachments[$senderId],
            '--client-id-prefix=media-'.$i,
        ], $senders, array_keys($senders))
    );

    foreach ($results as $i => $result) {
        expect($result->successful())->toBeTrue(
            "sender {$i} exited {$result->exitCode()}:\n".$result->output()."\n".$result->errorOutput()
        );
    }

    $total = SENDERS * $perSender;

    Invariants::assertContiguous((int) $conversation->id, $total);
    // Every one of these is an uncaptioned image, so the newest message's preview is the bare
    // marker rather than its body.
    Invariants::assertDenormalisedRowMatchesNewestMessage(
        (int) $conversation->id,
        "(chr(1) || 'image')",
    );
    Invariants::assertNoDeadlocks($deadlocksBefore, 'skein-test-postgres');

    // Every send bound, and bound to its own message.
    expect((int) DB::scalar('SELECT count(*) FROM attachments WHERE message_id IS NOT NULL'))->toBe($total)
        ->and((int) DB::scalar('SELECT count(DISTINCT message_id) FROM attachments WHERE message_id IS NOT NULL'))
        ->toBe($total)
        ->and((int) DB::scalar("SELECT count(*) FROM messages WHERE type = 'media'"))->toBe($total);
});

/*
 * Reacts and sends, concurrently, on one conversation
 *
 * The send transaction and the react transaction now allocate from the same counter row, so
 * this is the arrangement in which their lock orders meet:
 *
 * send conversations -> messages -> participants -> attachments react conversations -> messages
 * -> reactions
 */

it('allocates contiguous seq under concurrent sends and reacts with no deadlock', function () {
    ['conversation' => $conversation, 'senders' => $senders] = arena();

    $cid = (int) $conversation->id;
    $perProcess = (int) (getenv('SKEIN_CONCURRENCY_REACT_PER_SENDER') ?: 50);

    // Half the arena sends and half reacts, so the split scales with SENDERS rather than
    // pinning a number the release run would leave behind.
    $sending = array_slice($senders, 0, intdiv(SENDERS, 2));
    $reacting = array_slice($senders, intdiv(SENDERS, 2), intdiv(SENDERS, 2));

    // Three passes over the twenty seeded ids per reactor. The rotation is six long and a pass
    // is twenty, so no operation ever repeats the emoji it finds and every one of them
    // allocates -- which is what makes the arithmetic below an equality rather than a bound.
    $passes = 3;

    // Something to react TO, committed before any child starts. A reaction names an existing
    // message, so unlike a send it cannot bootstrap its own subject.
    $this->artisan('skein:burst-send', [
        '--conversation' => $cid,
        '--sender' => $senders[0],
        '--count' => 20,
        '--client-id-prefix' => 'react-seed',
    ])->assertSuccessful();

    $seeded = DB::table('messages')->where('conversation_id', $cid)
        ->orderBy('seq')->pluck('id')->map(fn ($id) => (int) $id)->all();

    expect($seeded)->toHaveCount(20);

    $deadlocksBefore = Invariants::deadlockCount();
    $revBefore = (int) DB::scalar('SELECT last_rev FROM conversations WHERE id = ?', [$cid]);

    // Senders and reactors on ONE conversation, in one backend each.
    $ids = implode(',', $seeded);
    $commands = [];

    foreach ($sending as $i => $senderId) {
        $commands[] = [
            PHP_BINARY, 'artisan', 'skein:burst-send',
            '--conversation='.$cid,
            '--sender='.$senderId,
            '--count='.$perProcess,
            '--client-id-prefix=mixed-'.$i,
        ];
    }

    foreach ($reacting as $reactorId) {
        $commands[] = [
            PHP_BINARY, 'artisan', 'skein:burst-react',
            '--user='.$reactorId,
            '--message-ids='.$ids,
            '--op=set',
            '--passes='.$passes,
        ];
    }

    ['results' => $results] = runConcurrently($commands);

    foreach ($results as $i => $result) {
        expect($result->successful())->toBeTrue(
            "process {$i} exited {$result->exitCode()}:\n".$result->output()."\n".$result->errorOutput()
        );

        expect($result->output())->not->toContain('server_error');
    }

    Invariants::assertNoDeadlocks($deadlocksBefore, 'skein-test-postgres');

    // A react consumes no `seq`, so the message count is the seeded rows plus the senders' --
    // and a react that ever allocated one would show up here as an overshoot rather than as a
    // gap.
    Invariants::assertContiguous($cid, 20 + count($sending) * $perProcess);
    Invariants::assertDenormalisedRowMatchesNewestMessage($cid);

    /*
     * And it DOES ride the same counter, exactly: every send allocated one `rev` and every
     * react allocated one, from the same row, interleaved across eight backends. `last_rev`
     * therefore runs ahead of `last_seq` by precisely the reactions that landed -- which is
     * the whole reason reactions need no second cursor, no second feed and no reconciliation
     * path of their own.
     */
    $conversation->refresh();

    $expectedReactOperations = count($reacting) * $passes * count($seeded);

    expect((int) $conversation->last_rev - $revBefore)
        ->toBe(count($sending) * $perProcess + $expectedReactOperations)
        ->and((int) $conversation->last_rev)->toBeGreaterThan((int) $conversation->last_seq);

    // One row per (message, user), held by `reactions_pkey` under every writer.
    expect((int) DB::scalar('SELECT count(*) FROM reactions'))
        ->toBe((int) DB::scalar('SELECT count(DISTINCT (message_id, user_id)) FROM reactions'))
        ->toBe(count($reacting) * count($seeded));
});
