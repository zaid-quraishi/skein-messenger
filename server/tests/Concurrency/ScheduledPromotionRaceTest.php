<?php

declare(strict_types=1);

use App\Actions\Scheduling\CancelScheduledMessage;
use App\Actions\Scheduling\PromoteScheduledMessages;
use App\Models\Conversation;
use App\Models\Participant;
use App\Models\User;
use Illuminate\Foundation\Testing\DatabaseTruncation;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Process;
use Illuminate\Support\Str;
use Tests\Concurrency\Invariants;
use Tests\TestCase;

uses(TestCase::class, DatabaseTruncation::class);

/**
 * How many rows the processes fight over. Each one is an independent race, so the count is how
 * many chances the run gets: one row would resolve by luck.
 */
define('SCHEDULED_CONTESTED', (int) (getenv('SKEIN_SCHEDULED_RACE_ROWS') ?: 40));

/**
 * One user, one conversation, SCHEDULED_CONTESTED rows already DUE -- all committed before any
 * child starts.
 *
 * The rows are inserted directly rather than parked through the API because the API refuses an
 * instant under sixty seconds out, deliberately, and what is under test is the promoter rather
 * than the park.
 *
 * @return array{cid: int, user: int, clients: list<string>}
 */
function scheduledRaceArena(int $rows = SCHEDULED_CONTESTED): array
{
    $user = User::factory()->create();

    // Saved Messages: the one DM that needs exactly one user, which is what
    // `conversations_dm_has_pair` and `conversations_dm_pair_ordered` admit.
    $conversation = Conversation::query()->create([
        'type' => 'dm',
        'created_by' => $user->id,
        'dm_lo_user_id' => $user->id,
        'dm_hi_user_id' => $user->id,
        'last_message_at' => now(),
    ]);

    Participant::query()->insert([
        'conversation_id' => $conversation->id,
        'user_id' => $user->id,
        'role' => 'member',
        'joined_at' => now(),
    ]);

    $clients = [];

    for ($i = 1; $i <= $rows; $i++) {
        $clientId = (string) Str::uuid();
        $clients[] = $clientId;

        DB::insert(<<<'SQL'
            INSERT INTO scheduled_messages
                (conversation_id, sender_id, sender_device_id, client_id, type, body, scheduled_at, created_at)
            VALUES (:cid, :sender, NULL, CAST(:client AS uuid), 'text', :body,
                    now() - interval '1 second', now() - interval '1 hour')
        SQL, [
            'cid' => $conversation->id,
            'sender' => $user->id,
            'client' => $clientId,
            'body' => "contested {$i}",
        ]);
    }

    return ['cid' => (int) $conversation->id, 'user' => (int) $user->id, 'clients' => $clients];
}

/** Rows whose outcome is BOTH a cancel and a message, or NEITHER. Must always be zero. */
function scheduledRaceUnresolved(): int
{
    return (int) DB::scalar(<<<'SQL'
        SELECT count(*)
          FROM scheduled_messages s
          LEFT JOIN messages m
            ON m.sender_id = s.sender_id AND m.client_id = s.client_id
         WHERE (s.canceled_at IS NOT NULL) = (m.id IS NOT NULL)
    SQL);
}

function scheduledRacePromoterCommand(): array
{
    return [PHP_BINARY, 'artisan', 'skein:promote-scheduled'];
}

it('never promotes a row whose cancel committed before the claim', function () {
    ['cid' => $cid, 'user' => $user, 'clients' => $clients] = scheduledRaceArena(8);

    foreach ($clients as $clientId) {
        app(CancelScheduledMessage::class)->handle($user, $cid, $clientId);
    }

    app(PromoteScheduledMessages::class)->handle();

    // The guarded claim matched zero rows, so nothing was sent and no allocation was consumed
    // -- not even one that was rolled back.
    expect((int) DB::scalar('SELECT count(*) FROM messages WHERE conversation_id = ?', [$cid]))->toBe(0)
        ->and((int) DB::scalar('SELECT last_seq FROM conversations WHERE id = ?', [$cid]))->toBe(0)
        ->and((int) DB::scalar('SELECT count(*) FROM scheduled_messages WHERE canceled_at IS NOT NULL'))->toBe(8)
        ->and((int) DB::scalar('SELECT count(*) FROM scheduled_messages WHERE promoted_at IS NOT NULL'))->toBe(0)
        ->and(scheduledRaceUnresolved())->toBe(0);
});

it('never cancels a row the promoter has already claimed, and still answers idempotently', function () {
    ['cid' => $cid, 'user' => $user, 'clients' => $clients] = scheduledRaceArena(8);

    app(PromoteScheduledMessages::class)->handle();

    foreach ($clients as $clientId) {
        app(CancelScheduledMessage::class)->handle($user, $cid, $clientId);
    }

    expect((int) DB::scalar('SELECT count(*) FROM messages WHERE conversation_id = ?', [$cid]))->toBe(8)
        ->and((int) DB::scalar('SELECT count(*) FROM scheduled_messages WHERE canceled_at IS NOT NULL'))->toBe(0)
        ->and((int) DB::scalar('SELECT count(*) FROM scheduled_messages WHERE promoted_at IS NOT NULL'))->toBe(8)
        ->and(scheduledRaceUnresolved())->toBe(0);

    Invariants::assertContiguous($cid, 8);
});

it('resolves two concurrent promoters over one batch to exactly one message per row', function () {
    ['cid' => $cid, 'clients' => $clients] = scheduledRaceArena();

    $deadlocksBefore = Invariants::deadlockCount();

    ['results' => $results] = runConcurrently([
        scheduledRacePromoterCommand(),
        scheduledRacePromoterCommand(),
    ]);

    foreach ($results as $i => $result) {
        expect($result->successful())->toBeTrue(
            "process {$i} exited {$result->exitCode()}:\n".$result->output()."\n".$result->errorOutput()
        );
    }

    /*
     * Exactly one message per row and exactly one `seq` consumed for it. The loser does not
     * reach `SendMessage` at all: its guarded claim blocks on the winner's row lock, then
     * matches zero rows once the winner commits -- so the dedupe probe stays the belt for a
     * MANUAL re-run rather than the mechanism that resolves this.
     */
    expect((int) DB::scalar('SELECT count(*) FROM messages WHERE conversation_id = ?', [$cid]))
        ->toBe(SCHEDULED_CONTESTED)
        ->and((int) DB::scalar('SELECT count(*) FROM scheduled_messages WHERE promoted_at IS NOT NULL'))
        ->toBe(SCHEDULED_CONTESTED)
        ->and(scheduledRaceUnresolved())->toBe(0);

    foreach ($clients as $clientId) {
        expect((int) DB::scalar('SELECT count(*) FROM messages WHERE client_id = CAST(? AS uuid)', [$clientId]))
            ->toBe(1);
    }

    Invariants::assertContiguous($cid, SCHEDULED_CONTESTED);
    Invariants::assertDenormalisedRowMatchesNewestMessage($cid);
    Invariants::assertNoDeadlocks($deadlocksBefore, 'skein-test-postgres');
});

it('never produces both a message and a cancelled row, and never neither', function () {
    ['cid' => $cid, 'user' => $user, 'clients' => $clients] = scheduledRaceArena();

    $deadlocksBefore = Invariants::deadlockCount();

    /*
     * Two promoter backends started without waiting, so this process -- a third real backend --
     * can issue its cancels while they run. `Process::start()` returns immediately;
     * `runConcurrently()` would block until both finished and would make every cancel late by
     * construction.
     *
     * Which side wins each row is genuinely nondeterministic and is not asserted.
     */
    $env = childEnv();

    $running = array_map(
        fn () => Process::env($env)->path(base_path())->timeout(600)->start(scheduledRacePromoterCommand()),
        [1, 2],
    );

    foreach ($clients as $clientId) {
        app(CancelScheduledMessage::class)->handle($user, $cid, $clientId);
    }

    foreach ($running as $i => $process) {
        $result = $process->wait();

        expect($result->successful())->toBeTrue(
            "process {$i} exited {$result->exitCode()}:\n".$result->output()."\n".$result->errorOutput()
        );
    }

    expect(scheduledRaceUnresolved())->toBe(0, 'a row resolved to both outcomes, or to neither');

    $cancelled = (int) DB::scalar('SELECT count(*) FROM scheduled_messages WHERE canceled_at IS NOT NULL');
    $messages = (int) DB::scalar('SELECT count(*) FROM messages WHERE conversation_id = ?', [$cid]);

    expect($cancelled + $messages)->toBe(SCHEDULED_CONTESTED)
        // A cancelled row is never claimed, so the two stamps are mutually exclusive as well
        // -- which is what makes "the row is not due" true rather than merely observed.
        ->and((int) DB::scalar(
            'SELECT count(*) FROM scheduled_messages WHERE canceled_at IS NOT NULL AND promoted_at IS NOT NULL'
        ))->toBe(0);

    // Whatever the split, the spine is gapless and starts at 1.
    if ($messages > 0) {
        Invariants::assertContiguous($cid, $messages);
        Invariants::assertDenormalisedRowMatchesNewestMessage($cid);
    }

    Invariants::assertNoDeadlocks($deadlocksBefore, 'skein-test-postgres');
});
