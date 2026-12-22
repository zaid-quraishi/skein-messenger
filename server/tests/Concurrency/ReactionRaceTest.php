<?php

declare(strict_types=1);

use App\Actions\Messaging\SendMessage;
use App\Console\Commands\BurstReact;
use App\Data\SendMessageData;
use App\Models\Conversation;
use App\Models\Participant;
use App\Models\User;
use Illuminate\Foundation\Testing\DatabaseTruncation;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;
use Tests\Concurrency\Invariants;
use Tests\TestCase;

uses(TestCase::class, DatabaseTruncation::class);

/**
 * How many messages the two processes fight over. Each one is an independent race, so the
 * count is how many chances the run gets: one pair would pass by luck roughly half the time
 * even with a broken implementation.
 */
define('REACTED_CONTESTED', (int) (getenv('SKEIN_REACTION_RACE_MESSAGES') ?: 40));

/**
 * One user, one conversation, REACTED_CONTESTED messages -- all committed before any child
 * starts.
 *
 * The messages go through the real `SendMessage`, so `seq`, `rev` and the chat-list
 * denormalisation are what production would have written and the standing invariants stay
 * assertable afterwards.
 *
 * @return array{cid: int, user: int, messages: list<int>}
 */
function reactionRaceArena(): array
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

    $send = app(SendMessage::class);
    $messages = [];

    for ($i = 1; $i <= REACTED_CONTESTED; $i++) {
        $messages[] = (int) $send->handle(new SendMessageData(
            conversationId: (int) $conversation->id,
            senderId: (int) $user->id,
            senderDeviceId: null,
            clientId: (string) Str::uuid(),
            type: 'text',
            body: "contested {$i}",
        ))['d']['message_id'];
    }

    return ['cid' => (int) $conversation->id, 'user' => (int) $user->id, 'messages' => $messages];
}

/**
 * The two argv arrays, walking the SAME ids in the SAME order as the SAME user.
 *
 * @param  list<int>  $messages
 * @return list<array<int, string>>
 */
function reactionRaceCommands(int $user, array $messages, array $first, array $second): array
{
    $base = [
        PHP_BINARY, 'artisan', 'skein:burst-react',
        '--user='.$user,
        '--message-ids='.implode(',', $messages),
    ];

    return [array_merge($base, $first), array_merge($base, $second)];
}

/**
 * Every (message, user) pair holding more than one row -- structurally impossible while
 * `reactions_pkey` exists, asked anyway because the claim under test is that the action never
 * depends on the key to hold it.
 */
function reactionRaceDuplicates(): int
{
    return (int) DB::scalar(<<<'SQL'
        SELECT count(*) FROM (
            SELECT 1 FROM reactions GROUP BY message_id, user_id HAVING count(*) > 1
        ) duplicated
    SQL);
}

it('resolves a concurrent set and clear on one message to exactly one row or none', function () {
    ['cid' => $cid, 'user' => $user, 'messages' => $messages] = reactionRaceArena();

    $deadlocksBefore = Invariants::deadlockCount();
    $revBefore = (int) DB::scalar('SELECT last_rev FROM conversations WHERE id = ?', [$cid]);

    ['results' => $results] = runConcurrently(reactionRaceCommands($user, $messages,
        ['--op=set', '--emoji-index=0'],
        ['--op=clear'],
    ));

    foreach ($results as $i => $result) {
        expect($result->successful())->toBeTrue(
            "process {$i} exited {$result->exitCode()}:\n".$result->output()."\n".$result->errorOutput()
        );
    }

    // Neither operation fails on account of the other. A read-then-write would surface here as
    // a 23505 rendered `server_error`, and a lock-order break as a 40P01 -- both of which are
    // ERR lines and neither of which is admissible.
    expect(countLines($results, 'ERR'))->toBe(0, 'no reaction may fail on account of the other')
        ->and(countLines($results, 'OK'))->toBe(2 * REACTED_CONTESTED);

    $rows = DB::select('SELECT message_id, emoji FROM reactions WHERE user_id = ?', [$user]);

    expect(reactionRaceDuplicates())->toBe(0, 'two rows for one user on one message')
        ->and(count($rows))->toBeLessThanOrEqual(REACTED_CONTESTED);

    foreach ($rows as $row) {
        // A set was the only operation that named an emoji, so a surviving row can carry no
        // other value -- and a lost update would show up as the clear's absence rather than as
        // a wrong emoji.
        expect($row->emoji)->toBe(BurstReact::EMOJI[0])
            ->and((int) $row->message_id)->toBeIn($messages);
    }

    Invariants::assertNoDeadlocks($deadlocksBefore, 'skein-test-postgres');

    $allocated = (int) DB::scalar('SELECT last_rev FROM conversations WHERE id = ?', [$cid]) - $revBefore;

    expect($allocated)->toBeGreaterThanOrEqual(REACTED_CONTESTED)
        ->toBeLessThanOrEqual(2 * REACTED_CONTESTED);

    // The reaction transaction touched no counter it had no business touching.
    Invariants::assertContiguous($cid, REACTED_CONTESTED);
    Invariants::assertDenormalisedRowMatchesNewestMessage($cid);
});

it('resolves two concurrent sets of different emoji to one row carrying one of them', function () {
    ['cid' => $cid, 'user' => $user, 'messages' => $messages] = reactionRaceArena();

    $deadlocksBefore = Invariants::deadlockCount();
    $revBefore = (int) DB::scalar('SELECT last_rev FROM conversations WHERE id = ?', [$cid]);

    ['results' => $results] = runConcurrently(reactionRaceCommands($user, $messages,
        ['--op=set', '--emoji-index=0'],
        ['--op=set', '--emoji-index=1'],
    ));

    foreach ($results as $i => $result) {
        expect($result->successful())->toBeTrue(
            "process {$i} exited {$result->exitCode()}:\n".$result->output()."\n".$result->errorOutput()
        );
    }

    expect(countLines($results, 'ERR'))->toBe(0)
        ->and(countLines($results, 'OK'))->toBe(2 * REACTED_CONTESTED);

    $rows = DB::select('SELECT message_id, emoji FROM reactions WHERE user_id = ?', [$user]);

    // Every message ends with EXACTLY one row here: both operations are sets, so whichever
    // committed second replaced rather than removed. The replace is `ON CONFLICT (message_id,
    // user_id) DO UPDATE`, one statement -- the one-per-user rule is held by the key rather
    // than by good behaviour.
    expect(reactionRaceDuplicates())->toBe(0)
        ->and($rows)->toHaveCount(REACTED_CONTESTED);

    foreach ($rows as $row) {
        expect($row->emoji)->toBeIn([BurstReact::EMOJI[0], BurstReact::EMOJI[1]]);
    }

    Invariants::assertNoDeadlocks($deadlocksBefore, 'skein-test-postgres');

    expect((int) DB::scalar('SELECT last_rev FROM conversations WHERE id = ?', [$cid]) - $revBefore)
        ->toBe(2 * REACTED_CONTESTED);

    Invariants::assertContiguous($cid, REACTED_CONTESTED);
});
