<?php

declare(strict_types=1);

use App\Jobs\FanOutReaction;
use App\Jobs\SendPushNotification;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;

/** @return array{last_rev: int, message_rev: int} */
function reactionNoOpRevisions(int $conversationId, int $messageId): array
{
    return [
        'last_rev' => (int) DB::table('conversations')->where('id', $conversationId)->value('last_rev'),
        'message_rev' => (int) DB::table('messages')->where('id', $messageId)->value('rev'),
    ];
}

it('short-circuits a repeated set with no rev, no dispatch and the same body', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');

    Queue::fake([FanOutReaction::class, SendPushNotification::class]);

    $first = react($ravi, $id, '👍')->assertOk();
    $after = reactionNoOpRevisions($cid, $id);

    // The fake is armed and the operation that DID change something dispatched through it --
    // without which everything below would pass with the listener removed.
    Queue::assertPushed(FanOutReaction::class, 1);

    /*
     * A full fake, and it resets the recorder: the claim about the second request is not "no
     * FanOutReaction and no SendPushNotification" but "nothing whatever", which is what makes
     * it survive a future third job on this path.
     */
    Queue::fake();

    $second = react($ravi, $id, '👍')->assertOk();

    expect($second->getContent())->toBe($first->getContent())
        ->and(reactionNoOpRevisions($cid, $id))->toBe($after)
        ->and(DB::table('reactions')->count())->toBe(1);

    Queue::assertNotPushed(FanOutReaction::class);
    Queue::assertNotPushed(SendPushNotification::class);
    Queue::assertNothingPushed();
});

it('short-circuits a clear on a clear with no rev, no dispatch and the same body', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');

    react($ravi, $id, '👍')->assertOk();

    Queue::fake([FanOutReaction::class, SendPushNotification::class]);

    $first = clearReaction($ravi, $id)->assertOk();
    $after = reactionNoOpRevisions($cid, $id);

    Queue::assertPushed(FanOutReaction::class, 1);

    Queue::fake();

    $second = clearReaction($ravi, $id)->assertOk();

    expect($second->getContent())->toBe($first->getContent())
        ->and(reactionNoOpRevisions($cid, $id))->toBe($after)
        ->and(DB::table('reactions')->count())->toBe(0);

    Queue::assertNotPushed(FanOutReaction::class);
    Queue::assertNotPushed(SendPushNotification::class);
    Queue::assertNothingPushed();
});

it('leaves another user reaction alone while short-circuiting the caller own', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');

    react($asha, $id, '❤️')->assertOk();

    // Ravi holds nothing, so his clear is a no-op -- and the probe is scoped to HIS row
    // through the classify's `LEFT JOIN reactions ... AND user_id = :me`, never to the
    // message's reactions as a whole.
    $before = reactionNoOpRevisions($cid, $id);

    $response = clearReaction($ravi, $id)->assertOk();

    expect(reactionNoOpRevisions($cid, $id))->toBe($before)
        ->and($response->json('d.reactions'))->toBe([['user_id' => (string) $ashaId, 'emoji' => '❤️']])
        ->and(DB::table('reactions')->count())->toBe(1);
});

/*
 * The rolled-back allocation
 *
 * The other half of "an operation that changes nothing allocates nothing": a transaction that
 * does allocate and then fails must give the number back, or a delta-sync client waits forever
 * for a `rev` no row will ever carry.
 *
 * A set against a tombstone is that transaction, reachable over HTTP: step 1 allocates, step
 * 2's guarded write matches nothing because `deleted_at IS NULL` is false, `refuse()` throws,
 * and Laravel unwinds the whole thing.
 */

it('gives the revision back when the transaction allocates and then fails', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $doomed = (int) send($ravi, $cid, 'doomed')->json('d.message_id');
    $keeper = (int) send($ravi, $cid, 'keeper')->json('d.message_id');

    $this->withToken($ravi)->deleteJson("/api/v1/messages/{$doomed}")->assertOk();

    $revBefore = (int) DB::table('conversations')->find($cid)->last_rev;

    react($ravi, $doomed, '👍')
        ->assertStatus(410)
        ->assertJsonPath('error.code', 'message_gone');

    expect((int) DB::table('conversations')->find($cid)->last_rev)
        ->toBe($revBefore, 'a refused react consumes no rev');

    // And the number the failed attempt would have used goes to the next committed mutation,
    // rather than being burned into a permanent gap the way a Postgres sequence would burn it.
    react($ravi, $keeper, '👍')->assertOk()->assertJsonPath('d.rev', $revBefore + 1);

    expect((int) DB::table('messages')->find($keeper)->rev)->toBe($revBefore + 1)
        ->and((int) DB::table('conversations')->find($cid)->last_rev)->toBe($revBefore + 1)
        ->and((int) DB::table('messages')->find($doomed)->rev)->toBeLessThan($revBefore + 1)
        ->and(DB::table('reactions')->count())->toBe(1);
});
