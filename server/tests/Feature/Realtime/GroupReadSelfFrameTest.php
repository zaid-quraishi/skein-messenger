<?php

declare(strict_types=1);

use App\Events\DeliveredUpdated;
use App\Events\ReadUpdated;
use App\Events\TicksUpdated;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;

/**
 * A three-member group whose members all sit at watermark 0 below three messages, so every
 * read below is a real advance.
 *
 * @return array{cid: int, ravi: string, asha: string, bo: string, ravi_id: int, asha_id: int, bo_id: int, seq: int}
 */
function grsfGroup(): array
{
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['token' => $bo, 'user' => $boUser] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    foreach (range(1, 3) as $i) {
        send($ravi, $cid, "m{$i}")->assertCreated();
    }

    DB::update(
        'UPDATE participants SET last_read_seq = 0, last_delivered_seq = 0 WHERE conversation_id = :cid',
        ['cid' => $cid],
    );

    return [
        'cid' => $cid,
        'ravi' => $ravi, 'asha' => $asha, 'bo' => $bo,
        'ravi_id' => (int) $raviUser->id, 'asha_id' => (int) $ashaUser->id, 'bo_id' => (int) $boUser->id,
        'seq' => (int) DB::table('conversations')->where('id', $cid)->value('last_seq'),
    ];
}

it('tells the group reader their own position on their own channels and on no one else\'s', function () {
    ['cid' => $cid, 'asha' => $asha, 'asha_id' => $ashaId, 'seq' => $seq] = grsfGroup();

    Event::fake([ReadUpdated::class, DeliveredUpdated::class, TicksUpdated::class]);

    test()->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => $seq]])
        ->assertNoContent();

    Event::assertDispatchedTimes(ReadUpdated::class, 1);

    Event::assertDispatched(ReadUpdated::class, function (ReadUpdated $e) use ($cid, $ashaId, $seq) {
        $channels = array_map(fn ($c) => (string) $c, $e->broadcastOn());
        sort($channels);
        $frame = $e->broadcastWith();

        return $e->conversationId === $cid
            && $e->userIds === [$ashaId]
            && $channels === ['presence-user.'.$ashaId, 'private-user.'.$ashaId]
            && $e->broadcastAs() === 'read.update'
            && $frame['t'] === 'read.update'
            && $frame['cid'] === (string) $cid
            && array_keys($frame['d']) === ['user_id', 'seq', 'at']
            && $frame['d']['user_id'] === $ashaId
            && $frame['d']['seq'] === $seq;
    });

    // The group still sends no per-user DELIVERED frame to anyone.
    Event::assertNotDispatched(DeliveredUpdated::class);
});

it('leaves ticks.update exactly as it was: to every member, only when the minimum rises', function () {
    ['cid' => $cid, 'ravi' => $ravi, 'asha' => $asha, 'bo' => $bo, 'ravi_id' => $r, 'asha_id' => $a, 'bo_id' => $b, 'seq' => $seq] = grsfGroup();

    Event::fake([ReadUpdated::class, TicksUpdated::class]);

    foreach ([$ravi, $asha] as $token) {
        test()->withToken($token)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => $seq]])
            ->assertNoContent();
    }

    // Bo still holds the minimum at 0: two real reads, no tick.
    Event::assertNotDispatched(TicksUpdated::class);

    test()->withToken($bo)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => $seq]])
        ->assertNoContent();

    Event::assertDispatchedTimes(TicksUpdated::class, 1);
    Event::assertDispatched(TicksUpdated::class, function (TicksUpdated $e) use ($r, $a, $b, $seq) {
        $users = $e->userIds;
        sort($users);
        $expected = [$r, $a, $b];
        sort($expected);

        return $users === $expected && $e->payload['read_seq'] === $seq;
    });

    // Three reads, three self frames, each addressed to its own reader alone.
    expect(Event::dispatched(ReadUpdated::class)->map(fn (array $args) => [$args[0]->userIds, $args[0]->payload['user_id']])->all())
        ->toBe([[[$r], $r], [[$a], $a], [[$b], $b]]);
});

it('sends nothing for a no-op group read', function () {
    ['cid' => $cid, 'asha' => $asha, 'seq' => $seq] = grsfGroup();

    test()->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => $seq]])
        ->assertNoContent();

    Event::fake([ReadUpdated::class, TicksUpdated::class]);

    // At the watermark, and below it: both are no-ops.
    test()->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => $seq]])
        ->assertNoContent();
    test()->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 1]])
        ->assertNoContent();

    Event::assertNotDispatched(ReadUpdated::class);
    Event::assertNotDispatched(TicksUpdated::class);
});

it('leaves the DM read as it was: one read.update, to both parties', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    send($ravi, $cid, 'hey')->assertCreated();

    Event::fake([ReadUpdated::class]);

    test()->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 1]])
        ->assertNoContent();

    // Exactly one frame: the group's self frame must not reach the DM branch as a second copy
    // to the reader.
    Event::assertDispatchedTimes(ReadUpdated::class, 1);
    Event::assertDispatched(ReadUpdated::class, function (ReadUpdated $e) use ($raviId, $ashaId) {
        $users = $e->userIds;
        sort($users);
        $expected = [$raviId, $ashaId];
        sort($expected);

        return $users === $expected && $e->payload['user_id'] === $ashaId;
    });
});
