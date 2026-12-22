<?php

declare(strict_types=1);

use App\Models\Conversation;
use App\Models\User;
use Illuminate\Foundation\Testing\DatabaseTruncation;
use Tests\Concurrency\Invariants;
use Tests\TestCase;

uses(TestCase::class, DatabaseTruncation::class);

define('DELETE_RACE_ROUNDS', (int) (getenv('SKEIN_DELETE_RACE_ROUNDS') ?: 25));

beforeEach(function () {
    expect(file_exists(base_path('bootstrap/cache/config.php')))
        ->toBeFalse('Run `php artisan config:clear` first: a cached config would send the child processes at the wrong database.');
});

/** @return array{cid: int, target: int} */
function deleteRaceArena(): array
{
    $target = User::factory()->create();
    $bystander = User::factory()->create();

    $conversation = Conversation::factory()->group($bystander, $target)->create();

    return ['cid' => (int) $conversation->id, 'target' => (int) $target->id];
}

it('never deadlocks an ordinary send against a concurrent deletion of its own sender', function () {
    $deadlocksBefore = Invariants::deadlockCount();

    // ALL pairs' fixtures committed up front, and every process launched in one
    // `runConcurrently()` call -- not one round at a time. A single pair of freshly-started
    // `php artisan` processes spends far more wall-clock time on framework bootstrap than on
    // the two-statement critical section this test needs them to overlap on, so a sequential
    // loop of N two-process rounds gives the scheduler almost no chance to land them together.
    // `DELETE_RACE_ROUNDS` pairs contending for the CPU/scheduler AT once, the same shape every
    // other file in this suite uses, is what actually produces genuine interleavings rather
    // than N independent near-misses.
    $arenas = [];
    for ($round = 0; $round < DELETE_RACE_ROUNDS; $round++) {
        $arenas[] = deleteRaceArena();
    }

    $commands = [];
    foreach ($arenas as $arena) {
        $commands[] = [
            PHP_BINARY, 'artisan', 'skein:burst-send',
            '--conversation='.$arena['cid'],
            '--sender='.$arena['target'],
            '--count=1',
        ];
        $commands[] = [
            PHP_BINARY, 'artisan', 'skein:burst-delete-account',
            '--user='.$arena['target'],
        ];
    }

    ['results' => $results] = runConcurrently($commands);

    $failures = [];
    foreach ($results as $i => $result) {
        if (! $result->successful()) {
            $failures[] = "process {$i}: ".trim($result->errorOutput().' '.$result->output());
        }
    }

    $deadlockFailures = array_values(array_filter(
        $failures,
        static fn (string $line) => str_contains($line, '40P01') || stripos($line, 'deadlock') !== false,
    ));

    expect($deadlockFailures)->toBe([], implode("\n", $deadlockFailures));

    Invariants::assertNoDeadlocks($deadlocksBefore);
});
