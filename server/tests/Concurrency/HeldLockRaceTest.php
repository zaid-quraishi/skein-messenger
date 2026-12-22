<?php

declare(strict_types=1);

use App\Actions\Conversations\AddMember;
use App\Actions\Conversations\CreateGroup;
use App\Actions\Conversations\GroupInviteCode;
use App\Actions\Conversations\JoinByInvite;
use App\Actions\Conversations\SetParticipantRole;
use App\Actions\Devices\RegisterDevice;
use App\Actions\Messaging\ReactMessage;
use App\Actions\Messaging\SendMessage;
use App\Actions\Pairing\ConfirmPairing;
use App\Actions\Pairing\OpenPairingSession;
use App\Actions\Scheduling\CancelScheduledMessage;
use App\Actions\Scheduling\PromoteScheduledMessages;
use App\Console\Commands\BurstReact;
use App\Data\SendMessageData;
use App\Models\Conversation;
use App\Models\User;
use Illuminate\Contracts\Process\InvokedProcess;
use Illuminate\Database\Events\QueryExecuted;
use Illuminate\Foundation\Testing\DatabaseTruncation;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Process;
use Illuminate\Support\Str;
use Tests\Concurrency\Invariants;
use Tests\TestCase;

/*
 * The races that throughput does not reach.
 *
 * The other files here start many processes and let the scheduler choose. That finds what nobody
 * thought of, but a window of two statements is far narrower than the time PHP takes to start, so
 * several of those runs stayed green with the lock they are about removed. Each case below puts
 * one real process in the window on purpose: this process runs the real action, stops right after
 * the statement that opens the window, starts a second process against it, waits until Postgres
 * says that one is blocked, and only then carries on.
 */

uses(TestCase::class, DatabaseTruncation::class);

/** Runs `$then` once, straight after this process's first statement containing `$sql`. */
function afterStatement(string $sql, Closure $then): void
{
    $armed = true;

    DB::listen(function (QueryExecuted $query) use (&$armed, $sql, $then): void {
        if ($armed && str_contains($query->sql, $sql)) {
            $armed = false;
            $then();
        }
    });
}

/**
 * Starts an artisan command and returns once its backend waits on a lock this process holds.
 *
 * @param  list<string>  $arguments
 */
function startBlocked(array $arguments): InvokedProcess
{
    $process = Process::env(childEnv())->path(base_path())->timeout(60)->start([PHP_BINARY, 'artisan', ...$arguments]);
    $deadline = microtime(true) + 30;

    while (microtime(true) < $deadline) {
        // The statistics view is a snapshot for the length of a transaction, and this is in one.
        DB::select('SELECT pg_stat_clear_snapshot()');
        $waiting = DB::scalar("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'");

        if ((int) $waiting > 0) {
            return $process;
        }

        if (! $process->running()) {
            throw new RuntimeException('the second process finished without ever being blocked: '.$process->output().$process->errorOutput());
        }

        usleep(20_000);
    }

    throw new RuntimeException('the second process never reached the lock');
}

it('lets a send finish while the deletion of its sender waits for the same conversation', function () {
    $sender = User::factory()->create();
    $conversation = Conversation::factory()->group(User::factory()->create(), $sender)->create();
    $deadlocksBefore = Invariants::deadlockCount();
    $deletion = null;

    $send = fn (string $body) => app(SendMessage::class)->handle(new SendMessageData(
        conversationId: (int) $conversation->id,
        senderId: (int) $sender->id,
        senderDeviceId: null,
        clientId: (string) Str::uuid(),
        type: 'text',
        body: $body,
    ));

    // The conversation names its last sender, and that foreign key would take the user row's
    // key share in the send's first statement.
    $send('first');

    // The send holds the conversation. The deletion holds its user row and waits. The send's
    // insert now needs a key share on that user row: with FOR UPDATE there, neither could move.
    afterStatement('UPDATE conversations', function () use (&$deletion, $sender): void {
        $deletion = startBlocked(['skein:burst-delete-account', '--user='.$sender->id]);
    });

    $ack = $send('still here');

    expect($ack['deduped'])->toBeFalse()
        ->and($deletion->wait()->successful())->toBeTrue($deletion->output());

    Invariants::assertNoDeadlocks($deadlocksBefore);
});

it('refuses the second of two admins stepping down at once', function () {
    [$first, $second, $member] = User::factory()->count(3)->create()->all();
    $cid = (int) Conversation::factory()->group($first, $second, $member)->create()->id;
    DB::update("UPDATE participants SET role = 'admin' WHERE conversation_id = ? AND user_id = ?", [$cid, $second->id]);
    $other = null;

    // Each still sees the other as an admin until one of them commits, so the check is only worth
    // something once the group's lock is held.
    afterStatement('UPDATE conversations', function () use (&$other, $cid, $second): void {
        $other = startBlocked([
            'skein:burst-membership', '--conversation='.$cid, '--actor='.$second->id,
            '--usernames='.$second->username, '--op=role', '--role=member',
        ]);
    });

    app(SetParticipantRole::class)->handle($cid, (int) $first->id, (int) $first->id, 'member');
    $other->wait();

    expect($other->output())->toContain('last_admin');
    assertPopulatedGroupHasAnAdmin($cid);
});

it('keeps the reaction set while the same user was clearing it, and counts both changes', function () {
    ['cid' => $cid, 'user' => $user, 'messages' => $messages] = reactionRaceArena();
    $message = $messages[0];
    $react = app(ReactMessage::class);
    $react->set($message, $user, BurstReact::EMOJI[0]);
    $revBefore = (int) DB::scalar('SELECT last_rev FROM conversations WHERE id = ?', [$cid]);
    $set = null;

    // The second device's set read "there is a reaction" before the clear removed it. As a read
    // and then an update it would change nothing and still be acknowledged; and a revision read
    // outside the lock would give both changes the same number, so a device would miss one.
    afterStatement('UPDATE conversations', function () use (&$set, $user, $message): void {
        $set = startBlocked(['skein:burst-react', '--user='.$user, '--message-ids='.$message, '--op=set', '--emoji-index=1']);
    });

    $react->clear($message, $user);

    expect($set->wait()->successful())->toBeTrue($set->output())
        ->and(DB::table('reactions')->where('user_id', $user)->pluck('emoji')->all())->toBe([BurstReact::EMOJI[1]])
        ->and((int) DB::scalar('SELECT last_rev FROM conversations WHERE id = ?', [$cid]) - $revBefore)->toBe(2);
});

it('sends nothing for rows cancelled after the promoter listed them as due', function () {
    ['cid' => $cid, 'user' => $user, 'clients' => $clients] = scheduledRaceArena(8);

    afterStatement('FROM scheduled_messages', function () use ($cid, $user, $clients): void {
        foreach ($clients as $client) {
            app(CancelScheduledMessage::class)->handle($user, $cid, $client);
        }
    });

    $counts = app(PromoteScheduledMessages::class)->handle();

    expect($counts['due'])->toBe(8)
        ->and($counts['skipped'])->toBe(8)
        ->and((int) DB::scalar('SELECT count(*) FROM messages WHERE conversation_id = ?', [$cid]))->toBe(0)
        ->and((int) DB::scalar('SELECT count(*) FROM scheduled_messages WHERE promoted_at IS NOT NULL'))->toBe(0);
});

it('leaves every row to the promoter that claimed it, without relying on the send to deduplicate', function () {
    ['cid' => $cid] = scheduledRaceArena(8);

    // A second promoter runs from start to finish between this one's list and its first claim.
    afterStatement('FROM scheduled_messages', function (): void {
        Process::env(childEnv())->path(base_path())->timeout(60)
            ->run([PHP_BINARY, 'artisan', 'skein:promote-scheduled'])->throw();
    });

    $counts = app(PromoteScheduledMessages::class)->handle();

    // The message count alone would hide a double claim: SendMessage collapses the repeat.
    expect($counts['skipped'])->toBe(8)
        ->and($counts['promoted'])->toBe(0);
    Invariants::assertContiguous($cid, 8);
});

/*
 * An account can be deleted while something is being created for it. Each of these four reads
 * "the account is live" and then writes; without a lock on that read, a deletion fits in between,
 * finishes, and the write lands on a dead account that nothing will clean up again. With it, the
 * deletion waits, runs afterwards, and takes the new row with it.
 */

it('makes a deletion wait for a sign-in, and then revokes the device it created', function () {
    $user = User::factory()->create();
    $deletion = null;

    afterStatement('SELECT id FROM users WHERE email', function () use (&$deletion, $user): void {
        $deletion = startBlocked(['skein:burst-delete-account', '--user='.$user->id]);
    });

    app(RegisterDevice::class)->handle((string) $user->email, ['name' => 'Pixel', 'platform' => 'android']);

    expect($deletion->wait()->successful())->toBeTrue($deletion->output())
        ->and(DB::table('devices')->where('user_id', $user->id)->count())->toBe(1)
        ->and(DB::table('devices')->where('user_id', $user->id)->whereNull('revoked_at')->count())->toBe(0);
});

it('makes a deletion wait for a browser being paired, and then revokes it', function () {
    $user = User::factory()->create();
    $code = app(OpenPairingSession::class)->handle('Laptop')['code'];
    $deletion = null;

    afterStatement('SELECT deleted_at FROM users', function () use (&$deletion, $user): void {
        $deletion = startBlocked(['skein:burst-delete-account', '--user='.$user->id]);
    });

    app(ConfirmPairing::class)->handle($user, $code);

    expect($deletion->wait()->successful())->toBeTrue($deletion->output())
        ->and(DB::table('devices')->where('user_id', $user->id)->count())->toBe(1)
        ->and(DB::table('devices')->where('user_id', $user->id)->whereNull('revoked_at')->count())->toBe(0);
});

it('makes a deletion wait for a group being created with that account, and then leaves it', function () {
    [$creator, $member] = User::factory()->count(2)->create()->all();
    $deletion = null;

    afterStatement('SELECT id FROM users WHERE id = ANY', function () use (&$deletion, $member): void {
        $deletion = startBlocked(['skein:burst-delete-account', '--user='.$member->id]);
    });

    $group = app(CreateGroup::class)->handle((int) $creator->id, 'Trip', null, [(string) $member->username], (string) Str::uuid());

    expect($deletion->wait()->successful())->toBeTrue($deletion->output())
        ->and(DB::table('participants')->where('conversation_id', $group['id'])->whereNull('left_at')->pluck('user_id')->map(intval(...))->all())
        ->toBe([(int) $creator->id]);
});

it('makes a deletion wait for that account being added to a group, and then leaves it', function () {
    [$admin, $member] = User::factory()->count(2)->create()->all();
    $cid = (int) Conversation::factory()->group($admin)->create()->id;
    $deletion = null;

    afterStatement('SELECT id FROM users WHERE id = ANY', function () use (&$deletion, $member): void {
        $deletion = startBlocked(['skein:burst-delete-account', '--user='.$member->id]);
    });

    app(AddMember::class)->handle($cid, (int) $admin->id, (string) $member->username);

    expect($deletion->wait()->successful())->toBeTrue($deletion->output())
        ->and(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->pluck('user_id')->map(intval(...))->all())
        ->toBe([(int) $admin->id]);
});

it('makes the revocation of an invite link wait for the join that already used it', function () {
    [$admin, $joiner] = User::factory()->count(2)->create()->all();
    $cid = (int) Conversation::factory()->group($admin)->create()->id;
    $code = app(GroupInviteCode::class)->mint($cid, (int) $admin->id);
    $revocation = null;

    // Without the lock the link is revoked, the admin is told so, and the join goes through anyway.
    afterStatement('WHERE c.invite_code =', function () use (&$revocation, $cid, $admin): void {
        $revocation = startBlocked([
            'skein:burst-membership', '--conversation='.$cid, '--actor='.$admin->id, '--op=revoke-invite',
        ]);
    });

    app(JoinByInvite::class)->join($code, (int) $joiner->id);

    expect($revocation->wait()->output())->toContain('OK')
        ->and(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->count())->toBe(2)
        ->and(DB::table('conversations')->where('id', $cid)->value('invite_code'))->toBeNull();
});
