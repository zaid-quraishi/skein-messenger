<?php

declare(strict_types=1);

use App\Models\Conversation;
use App\Models\User;
use Illuminate\Foundation\Testing\DatabaseTruncation;
use Illuminate\Support\Facades\DB;
use Tests\Concurrency\Invariants;
use Tests\TestCase;

uses(TestCase::class, DatabaseTruncation::class);

define('ADD_MEMBER_RACE_ROUNDS', (int) (getenv('SKEIN_ADD_MEMBER_RACE_ROUNDS') ?: 25));

beforeEach(function () {
    expect(file_exists(base_path('bootstrap/cache/config.php')))
        ->toBeFalse('Run `php artisan config:clear` first: a cached config would send the child processes at the wrong database.');
});

/** @return array{cid: int, admin: int, target: int, targetUsername: string} */
function addMemberRaceArena(): array
{
    $admin = User::factory()->create();
    $target = User::factory()->create();

    $conversation = Conversation::factory()->group($admin)->create();

    return [
        'cid' => (int) $conversation->id,
        'admin' => (int) $admin->id,
        'target' => (int) $target->id,
        'targetUsername' => (string) $target->username,
    ];
}

it('never leaves a deleted account as a current member, and never deadlocks, when AddMember races the deletion of its own target', function () {
    $deadlocksBefore = Invariants::deadlockCount();

    $arenas = [];
    for ($round = 0; $round < ADD_MEMBER_RACE_ROUNDS; $round++) {
        $arenas[] = addMemberRaceArena();
    }

    $commands = [];
    foreach ($arenas as $arena) {
        $commands[] = [
            PHP_BINARY, 'artisan', 'skein:burst-membership',
            '--conversation='.$arena['cid'],
            '--actor='.$arena['admin'],
            '--usernames='.$arena['targetUsername'],
            '--op=add',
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

    // Neither command may ever crash: `BurstMembership` prints an `ApiException` (username
    // unknown, a normal outcome of losing the race) as an ERR line and still exits 0, so a
    // non-zero exit here is a genuine server error -- a 40P01 above all.
    expect($failures)->toBe([], implode("\n", $failures));

    foreach ($arenas as $arena) {
        $current = (int) DB::table('participants')
            ->where('conversation_id', $arena['cid'])
            ->where('user_id', $arena['target'])
            ->whereNull('left_at')
            ->count();

        expect($current)->toBe(0, "target {$arena['target']} in conversation {$arena['cid']} was left as a current member of a deleted account");
    }

    Invariants::assertNoDeadlocks($deadlocksBefore);
});
