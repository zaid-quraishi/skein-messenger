<?php

declare(strict_types=1);

use App\Actions\Conversations\MembershipTransaction;
use App\Models\Conversation;
use App\Models\User;
use Illuminate\Foundation\Testing\DatabaseTruncation;
use Illuminate\Support\Facades\DB;
use Tests\Concurrency\Invariants;
use Tests\TestCase;

/*
 * Group membership under concurrency
 *
 * php artisan test --testsuite=Concurrency
 */

uses(TestCase::class, DatabaseTruncation::class);

define('GROUP_ADDERS', (int) (getenv('SKEIN_GROUP_ADDERS') ?: 6));
define('GROUP_SENDERS', (int) (getenv('SKEIN_GROUP_SENDERS') ?: 4));
define('GROUP_PER_SENDER', (int) (getenv('SKEIN_GROUP_PER_SENDER') ?: 40));

/**
 * A committed group with `$seats` members, plus `$candidates` outsiders to add.
 *
 * @return array{cid: int, admin: User, members: list<User>, candidates: list<User>}
 */
function groupArena(int $seats = 4, int $candidates = 12): array
{
    $admin = User::factory()->create();
    $members = User::factory()->count($seats - 1)->create();

    $conversation = Conversation::factory()->group($admin, ...$members->all())->create();

    return [
        'cid' => (int) $conversation->id,
        'admin' => $admin,
        'members' => $members->all(),
        'candidates' => User::factory()->count($candidates)->create()->all(),
    ];
}

/**
 * The whole point of the last variant, asked directly: no committed state may hold
 * participants without holding an admin among them.
 */
function assertPopulatedGroupHasAnAdmin(int $conversationId): void
{
    $counts = DB::selectOne(<<<'SQL'
        SELECT count(*) FILTER (WHERE left_at IS NULL)                       AS current,
               count(*) FILTER (WHERE left_at IS NULL AND role = 'admin')    AS admins
          FROM participants
         WHERE conversation_id = ?
    SQL, [$conversationId]);

    expect((int) $counts->current === 0 || (int) $counts->admins >= 1)->toBeTrue(sprintf(
        'populated group with no admin: %d current participants, %d admins',
        (int) $counts->current,
        (int) $counts->admins,
    ));
}

beforeEach(function () {
    expect(file_exists(base_path('bootstrap/cache/config.php')))
        ->toBeFalse('Run `php artisan config:clear` first: a cached config would send the child processes at the wrong database.');
});

/* Variant 1 -- concurrent adds interleaved with concurrent sends */

it('interleaves adds and sends with no deadlock and a contiguous seq', function () {
    ['cid' => $cid, 'admin' => $admin, 'members' => $members, 'candidates' => $candidates] = groupArena(
        candidates: GROUP_ADDERS,
    );

    $deadlocksBefore = Invariants::deadlockCount();

    // Each adder adds a DIFFERENT user, so every add must succeed; the senders hammer the same
    // conversation row the adders are allocating on, which is the contention the lock order
    // exists to survive.
    $commands = [];

    foreach ($candidates as $i => $candidate) {
        $commands[] = [
            PHP_BINARY, 'artisan', 'skein:burst-membership',
            '--conversation='.$cid,
            '--actor='.($i % 2 === 0 ? $admin->id : $members[0]->id),
            '--usernames='.$candidate->username,
            '--op=add',
        ];
    }

    foreach (range(0, GROUP_SENDERS - 1) as $i) {
        $commands[] = [
            PHP_BINARY, 'artisan', 'skein:burst-send',
            '--conversation='.$cid,
            '--sender='.($i === 0 ? $admin->id : $members[$i % count($members)]->id),
            '--count='.GROUP_PER_SENDER,
            '--client-id-prefix=group-'.$i,
        ];
    }

    ['results' => $results] = runConcurrently($commands);

    foreach ($results as $i => $result) {
        expect($result->successful())->toBeTrue(
            "process {$i} exited {$result->exitCode()}:\n".$result->output()."\n".$result->errorOutput()
        );
        // A 40P01 absorbed anywhere would show up as a server_error line rather than as a
        // clean outcome.
        expect($result->output())->not->toContain('server_error');
    }

    Invariants::assertNoDeadlocks($deadlocksBefore, 'skein-test-postgres');

    // seq 1 is group_created, then GROUP_ADDERS member_added events and GROUP_SENDERS x
    // GROUP_PER_SENDER text messages, contiguous and gapless however the two kinds
    // interleaved.
    Invariants::assertContiguous($cid, 1 + GROUP_ADDERS + GROUP_SENDERS * GROUP_PER_SENDER);

    expect(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->count())
        ->toBe(4 + GROUP_ADDERS);

    foreach ($candidates as $candidate) {
        expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $candidate->id)->count())
            ->toBe(1, "{$candidate->username} has more or fewer than one participant record");
    }
});

/*
 * Variant 2 -- every process adds the same user
 *
 * "Two concurrent adds of the same user produce one membership and neither request fails" is a
 * claim until the two are genuinely interleaved.
 */

it('collapses concurrent adds of one user to a single membership and a single event', function () {
    ['cid' => $cid, 'admin' => $admin, 'members' => $members, 'candidates' => $candidates] = groupArena(candidates: 1);

    $target = $candidates[0];
    $actors = [$admin, ...$members];
    $deadlocksBefore = Invariants::deadlockCount();

    ['results' => $results] = runConcurrently(array_map(fn (int $i) => [
        PHP_BINARY, 'artisan', 'skein:burst-membership',
        '--conversation='.$cid,
        '--actor='.$actors[$i % count($actors)]->id,
        '--usernames='.$target->username,
        '--op=add',
    ], range(0, GROUP_ADDERS - 1)));

    foreach ($results as $i => $result) {
        // Neither the winner nor any loser fails: the loser's guarded write matches nothing,
        // its allocation rolls back, and it reports success.
        expect($result->successful())->toBeTrue($result->errorOutput())
            ->and($result->output())->toContain("OK\tadd\t{$target->username}");
    }

    Invariants::assertNoDeadlocks($deadlocksBefore, 'skein-test-postgres');
    Invariants::assertContiguous($cid, 2);

    expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $target->id)->count())->toBe(1)
        ->and(DB::table('messages')->where('conversation_id', $cid)->where('type', 'system')->count())->toBe(2);
});

/* Variant 3 -- the cap under genuine contention */

it('holds the participant cap however concurrent adds interleave', function () {
    $admin = User::factory()->create();

    // Creator + 498 = 499, so exactly one place is left and several processes are competing
    // for it.
    $conversation = Conversation::factory()->group($admin)->withMembers(MembershipTransaction::CAP - 2)->create();
    $cid = (int) $conversation->id;

    expect(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->count())
        ->toBe(MembershipTransaction::CAP - 1);

    $candidates = User::factory()->count(GROUP_ADDERS)->create();
    $deadlocksBefore = Invariants::deadlockCount();

    ['results' => $results] = runConcurrently($candidates->map(fn (User $candidate) => [
        PHP_BINARY, 'artisan', 'skein:burst-membership',
        '--conversation='.$cid,
        '--actor='.$admin->id,
        '--usernames='.$candidate->username,
        '--op=add',
    ])->all());

    $accepted = 0;
    $rejected = 0;

    foreach ($results as $result) {
        expect($result->successful())->toBeTrue($result->errorOutput());

        $accepted += substr_count($result->output(), "OK\tadd\t");
        $rejected += substr_count($result->output(), 'username:group_full');
    }

    Invariants::assertNoDeadlocks($deadlocksBefore, 'skein-test-postgres');

    // Exactly one place, exactly one winner, and the cap holds regardless of the interleaving
    // -- because every path that changes the count takes step 1's lock before counting.
    expect($accepted)->toBe(1)
        ->and($rejected)->toBe(GROUP_ADDERS - 1)
        ->and(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->count())
        ->toBe(MembershipTransaction::CAP);
});

/* Variant 4 -- the invariant no single operation owns */

it('keeps at least one admin in every committed state after a randomised sequence', function () {
    ['cid' => $cid, 'admin' => $admin, 'members' => $members, 'candidates' => $candidates] = groupArena(
        seats: 6,
        candidates: 6,
    );

    // Everyone an admin, so the sequence below has real admins to remove, demote and lose --
    // with one admin the invariant is trivially preserved by the last-admin refusals alone and
    // nothing is being tested.
    DB::update("UPDATE participants SET role = 'admin' WHERE conversation_id = ?", [$cid]);

    $deadlocksBefore = Invariants::deadlockCount();
    $seats = [$admin, ...$members];

    $commands = [];

    foreach ($candidates as $i => $candidate) {
        $commands[] = [
            PHP_BINARY, 'artisan', 'skein:burst-membership',
            '--conversation='.$cid, '--actor='.$seats[$i % count($seats)]->id,
            '--usernames='.$candidate->username, '--op=add',
        ];
    }

    // Removals, demotions and leaves aimed at each other, all in flight at once.
    foreach ($seats as $i => $seat) {
        $victim = $seats[($i + 1) % count($seats)];

        $commands[] = [
            PHP_BINARY, 'artisan', 'skein:burst-membership',
            '--conversation='.$cid, '--actor='.$seat->id,
            '--usernames='.$victim->username, '--op=remove',
        ];

        $commands[] = [
            PHP_BINARY, 'artisan', 'skein:burst-membership',
            '--conversation='.$cid, '--actor='.$seat->id,
            '--usernames='.$seat->username, '--op=role', '--role=member',
        ];

        if ($i % 3 === 0) {
            $commands[] = [
                PHP_BINARY, 'artisan', 'skein:burst-membership',
                '--conversation='.$cid, '--actor='.$seat->id, '--op=leave',
            ];
        }
    }

    ['results' => $results] = runConcurrently($commands);

    foreach ($results as $i => $result) {
        // Every refusal in this variant is an ApiException outcome -- 404, admin_required,
        // last_admin, group_full -- so a non-zero exit means an exception nobody modelled, and
        // a `40P01` above all.
        expect($result->successful())->toBeTrue(
            "process {$i} crashed:\n".$result->output()."\n".$result->errorOutput()
        );
    }

    Invariants::assertNoDeadlocks($deadlocksBefore, 'skein-test-postgres');
    Invariants::assertContiguous($cid);
    assertPopulatedGroupHasAnAdmin($cid);

    // At most one participant record per (conversation, user) survived all of it.
    expect((int) DB::scalar(
        'SELECT count(*) - count(DISTINCT user_id) FROM participants WHERE conversation_id = ?',
        [$cid],
    ))->toBe(0);

    // And a second pass over the wreckage still cannot leave it unadministrable.
    ['results' => $more] = runConcurrently(array_map(fn (User $seat) => [
        PHP_BINARY, 'artisan', 'skein:burst-membership',
        '--conversation='.$cid, '--actor='.$seat->id, '--op=leave',
    ], $seats));

    foreach ($more as $result) {
        expect($result->successful())->toBeTrue($result->errorOutput());
    }

    Invariants::assertContiguous($cid);
    assertPopulatedGroupHasAnAdmin($cid);
});
