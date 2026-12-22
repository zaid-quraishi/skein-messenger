<?php

declare(strict_types=1);

use App\Models\Attachment;
use App\Models\Conversation;
use App\Models\Participant;
use App\Models\User;
use Illuminate\Contracts\Process\ProcessResult;
use Illuminate\Foundation\Testing\DatabaseTruncation;
use Illuminate\Support\Facades\DB;
use Tests\Concurrency\Invariants;
use Tests\TestCase;

uses(TestCase::class, DatabaseTruncation::class);

/**
 * How many attachments the two processes fight over. Each one is an independent race, so the
 * count is how many chances the run gets to catch a read-then-write -- one pair would pass by
 * luck roughly half the time even with the bug.
 */
define('CONTESTED', (int) (getenv('SKEIN_BINDING_RACE_ATTACHMENTS') ?: 40));

/**
 * One user, two conversations, and CONTESTED unbound attachments they own -- all committed
 * before any child starts.
 *
 * Two conversations, and that is the whole test. The sender is the same user in both processes
 * because only the uploader may bind, so two senders would both be refused as not-found and no
 * race would happen. But two sends into one conversation do not race on the attachment either:
 * step 1 takes the conversation row lock and holds it to commit, so the second send cannot
 * reach the binding statement until the first has committed and its bind is visible.
 *
 * @return array{conversations: list<int>, sender: int, attachments: list<int>}
 */
function contestedArena(): array
{
    $user = User::factory()->create();
    $conversations = [];

    foreach (['Left', 'Right'] as $title) {
        // Groups rather than DMs: `conversations_dm_pair_unique` admits exactly one self-DM
        // per user, and this needs two conversations one user is in.
        $conversation = Conversation::query()->create([
            'type' => 'group',
            'title' => $title,
            'created_by' => $user->id,
            'last_message_at' => now(),
        ]);

        Participant::query()->insert([
            'conversation_id' => $conversation->id,
            'user_id' => $user->id,
            'role' => 'admin',
            'joined_at' => now(),
        ]);

        $conversations[] = (int) $conversation->id;
    }

    $attachments = Attachment::factory()
        ->count(CONTESTED)
        ->image()
        ->create(['uploader_id' => $user->id])
        ->map(fn (Attachment $a) => (int) $a->id)
        ->all();

    return ['conversations' => $conversations, 'sender' => (int) $user->id, 'attachments' => $attachments];
}

/**
 * `ACK` and `ERR` lines carrying a given code, across every process.
 *
 * @param  list<ProcessResult>  $results
 */
function countLines(array $results, string $prefix, ?string $code = null): int
{
    $found = 0;

    foreach ($results as $result) {
        foreach (explode("\n", str_replace("\r", '', $result->output())) as $line) {
            if (! str_starts_with($line, $prefix)) {
                continue;
            }

            if ($code === null || str_contains($line, "\t{$code}\t")) {
                $found++;
            }
        }
    }

    return $found;
}

it('resolves two concurrent sends naming one attachment to exactly one binding', function () {
    ['conversations' => $conversations, 'sender' => $sender, 'attachments' => $attachments] = contestedArena();

    $deadlocksBefore = Invariants::deadlockCount();
    $ids = implode(',', $attachments);

    // Both processes walk the SAME attachment list in the same order, as the same user, into
    // DIFFERENT conversations, with distinct client_id prefixes -- so every pair is a pair of
    // genuinely distinct sends rather than a deduplication hit, and nothing but the attachment
    // row can serialise them.
    ['results' => $results] = runConcurrently(array_map(fn (int $cid, int $i) => [
        PHP_BINARY, 'artisan', 'skein:burst-send',
        '--conversation='.$cid,
        '--sender='.$sender,
        '--count='.CONTESTED,
        '--type=media',
        '--attachment-ids='.$ids,
        '--client-id-prefix=race-'.$i,
    ], $conversations, array_keys($conversations)));

    // Exit status is deliberately NOT asserted: half of these sends are supposed to fail, and
    // `skein:burst-send` reports a non-zero exit when any does.
    $acks = countLines($results, 'ACK');
    $conflicts = countLines($results, 'ERR', 'attachment_conflict');
    $otherErrors = countLines($results, 'ERR') - $conflicts;

    expect($acks)->toBe(CONTESTED, 'every attachment must have bound exactly once')
        ->and($conflicts)->toBe(CONTESTED, 'every loser must be a conflict')
        ->and($otherErrors)->toBe(0, 'no send may fail for any other reason');

    /*
     * Exactly one seq consumed per attachment, and the losers consumed none. Contiguity is
     * asserted per conversation with no expected count -- how the CONTESTED wins split between
     * the two is genuinely nondeterministic -- and a gap in either would be a refused send
     * that burned its allocation instead of rolling it back.
     */
    foreach ($conversations as $cid) {
        Invariants::assertContiguous($cid);
        Invariants::assertDenormalisedRowMatchesNewestMessage($cid, "(chr(1) || 'image')");
    }

    Invariants::assertNoDeadlocks($deadlocksBefore, 'skein-test-postgres');

    expect((int) DB::scalar('SELECT coalesce(sum(last_seq), 0) FROM conversations'))
        ->toBe(CONTESTED, 'exactly one seq consumed across the two conversations per attachment');

    $bound = DB::selectOne(<<<'SQL'
        SELECT count(*)                    AS bound,
               count(DISTINCT message_id)  AS messages
          FROM attachments
         WHERE message_id IS NOT NULL
    SQL);

    expect((int) $bound->bound)->toBe(CONTESTED)
        // One message per attachment: a lost update would show two attachments sharing a
        // message id, or two messages for one attachment.
        ->and((int) $bound->messages)->toBe(CONTESTED)
        ->and((int) DB::scalar('SELECT count(*) FROM messages'))->toBe(CONTESTED);
});
