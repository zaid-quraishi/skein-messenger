<?php

declare(strict_types=1);

use App\Actions\Conversations\RemoveMember;
use App\Actions\Users\DeleteAccount;
use App\Actions\Watermarks\AdvanceDelivered;
use App\Actions\Watermarks\AdvanceRead;
use App\Events\DeliveredUpdated;
use App\Events\ReadUpdated;
use App\Events\TicksUpdated;
use App\Models\Conversation;
use App\Models\User;
use App\Support\GroupTicks;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;

/**
 * A group of `$members` members (creator included) holding `$messages` text messages, with
 * every watermark reset to zero.
 *
 * The reset is load-bearing, not tidying. `group()` mints `group_created` through the real
 * action, which advances the CREATOR's own watermarks to seq 1 -- so without it the creator is
 * the only member off the floor and "four advance, the fifth crosses" would be asserting
 * against a MIN that was never 0 to begin with.
 *
 * @return array{cid: int, members: list<int>, last_seq: int}
 */
function groupAt(int $members, int $messages): array
{
    $users = User::factory()->count($members)->create();

    $conversation = Conversation::factory()
        ->group($users[0], ...$users->slice(1)->all())
        ->withMessages($messages)
        ->create();

    $cid = (int) $conversation->id;

    DB::update(
        'UPDATE participants SET last_read_seq = 0, last_delivered_seq = 0 WHERE conversation_id = :cid',
        ['cid' => $cid],
    );

    return [
        'cid' => $cid,
        'members' => $users->map(fn (User $u) => (int) $u->id)->all(),
        'last_seq' => (int) DB::table('conversations')->where('id', $cid)->value('last_seq'),
    ];
}

/** @return list<array<string, mixed>> The `d` payload of every ticks.update so far. */
function ticksPayloads(): array
{
    return Event::dispatched(TicksUpdated::class)
        ->map(fn (array $args) => $args[0]->broadcastWith()['d'])
        ->values()
        ->all();
}

it('broadcasts nothing until the last member crosses, then exactly one ticks.update', function () {
    ['cid' => $cid, 'members' => $members, 'last_seq' => $seq] = groupAt(5, 9);

    Event::fake([TicksUpdated::class, ReadUpdated::class, DeliveredUpdated::class]);

    // Four of five advance delivered to the frontier. The MIN is pinned at 0 by whichever
    // member has not moved, so each of these is a real watermark write that produces no frame
    // at all.
    foreach (array_slice($members, 0, 4) as $userId) {
        expect(app(AdvanceDelivered::class)->handle($cid, $userId, $seq))->toBeTrue();
    }

    Event::assertNotDispatched(TicksUpdated::class);

    // The straggler crosses and the aggregate jumps 0 -> frontier in one step.
    app(AdvanceDelivered::class)->handle($cid, $members[4], $seq);

    expect(ticksPayloads())->toBe([['read_seq' => 0, 'delivered_seq' => $seq]]);

    // Now the read crossing, the second and last frame this message can cost.
    foreach ($members as $userId) {
        app(AdvanceRead::class)->handle($cid, $userId, $seq);
    }

    expect(ticksPayloads())->toBe([
        ['read_seq' => 0, 'delivered_seq' => $seq],
        ['read_seq' => $seq, 'delivered_seq' => $seq],
    ]);

    expect(Event::dispatched(TicksUpdated::class))->toHaveCount(2);
});

it('emits no per-user read or delivered frame to a peer in a group, ever', function () {
    ['cid' => $cid, 'members' => $members, 'last_seq' => $seq] = groupAt(5, 9);

    Event::fake([TicksUpdated::class, ReadUpdated::class, DeliveredUpdated::class]);

    foreach ($members as $userId) {
        app(AdvanceDelivered::class)->handle($cid, $userId, $seq);
        app(AdvanceRead::class)->handle($cid, $userId, $seq);
    }

    // Not fewer of them: none reaches a peer.
    Event::assertNotDispatched(DeliveredUpdated::class);

    expect(Event::dispatched(ReadUpdated::class)->map(fn (array $args) => [$args[0]->userIds, $args[0]->payload['user_id']])->all())
        ->toBe(array_map(fn (int $id) => [[$id], $id], $members));
});

it('carries the aggregate as two integers addressed to every current participant', function () {
    ['cid' => $cid, 'members' => $members, 'last_seq' => $seq] = groupAt(3, 5);

    Event::fake([TicksUpdated::class]);

    foreach ($members as $userId) {
        app(AdvanceRead::class)->handle($cid, $userId, $seq);
    }

    Event::assertDispatched(TicksUpdated::class, function (TicksUpdated $event) use ($cid, $members, $seq) {
        expect($event->broadcastAs())->toBe('ticks.update')
            ->and($event->broadcastWith())->toBe([
                'v' => 1,
                't' => 'ticks.update',
                'cid' => (string) $cid,
                'd' => ['read_seq' => $seq, 'delivered_seq' => $seq],
            ]);

        // No `user_id` anywhere: whose watermark moved is precisely the fact the aggregate
        // exists to stop putting on the wire.
        expect($event->broadcastWith()['d'])->not->toHaveKey('user_id');

        $channels = array_map(fn ($channel) => (string) $channel, $event->broadcastOn());

        // Both channel names per member -- see `TicksUpdated::broadcastOn()`.
        expect($channels)->toEqualCanonicalizing([
            ...array_map(fn (int $id) => 'private-user.'.$id, $members),
            ...array_map(fn (int $id) => 'presence-user.'.$id, $members),
        ]);

        return true;
    });

    expect(Event::dispatched(TicksUpdated::class))->toHaveCount(1);
});

it('jumps the aggregate when the member holding it stops being a participant', function () {
    ['cid' => $cid, 'members' => $members, 'last_seq' => $seq] = groupAt(5, 446);

    expect($seq)->toBe(447);

    $straggler = $members[4];

    foreach (array_slice($members, 0, 4) as $userId) {
        app(AdvanceDelivered::class)->handle($cid, $userId, $seq);
    }
    app(AdvanceDelivered::class)->handle($cid, $straggler, 12);

    expect(GroupTicks::mins($cid))->toBe(['read' => 0, 'delivered' => 12]);

    Event::fake([TicksUpdated::class]);

    // Through the real membership transaction, not a simulation of it: the admin who created
    // the group removes the straggler.
    $admin = (int) DB::table('participants')->where('conversation_id', $cid)
        ->where('role', 'admin')->value('user_id');

    app(RemoveMember::class)->handle($cid, $admin, $straggler);

    expect(ticksPayloads())->toBe([['read_seq' => 0, 'delivered_seq' => 447]]);

    // And the departed member is not addressed by the frame that their departure caused.
    Event::assertDispatched(TicksUpdated::class, fn (TicksUpdated $e) => ! in_array($straggler, $e->userIds, true)
        && count($e->userIds) === 4);
});

it('excludes a member who deleted their account from the tick aggregate and its audience', function () {
    ['cid' => $cid, 'members' => $members, 'last_seq' => $seq] = groupAt(5, 446);

    expect($seq)->toBe(447);

    $straggler = $members[4];

    foreach (array_slice($members, 0, 4) as $userId) {
        app(AdvanceDelivered::class)->handle($cid, $userId, $seq);
    }
    app(AdvanceDelivered::class)->handle($cid, $straggler, 12);

    expect(GroupTicks::mins($cid))->toBe(['read' => 0, 'delivered' => 12]);

    Event::fake([TicksUpdated::class]);

    $stragglerUser = User::find($straggler);
    app(DeleteAccount::class)->handle($stragglerUser, $stragglerUser->username);

    expect(GroupTicks::mins($cid))->toBe(['read' => 0, 'delivered' => 447]);

    // And the deleted member is not addressed by the frame their own departure caused.
    Event::assertDispatched(TicksUpdated::class, fn (TicksUpdated $e) => ! in_array($straggler, $e->userIds, true)
        && count($e->userIds) === 4);
});

it('holds the aggregate at zero while one member has never come online', function () {
    ['cid' => $cid, 'members' => $members, 'last_seq' => $seq] = groupAt(5, 20);

    Event::fake([TicksUpdated::class]);

    foreach (array_slice($members, 0, 4) as $userId) {
        app(AdvanceRead::class)->handle($cid, $userId, $seq);
    }

    // Four members fully caught up, eight watermark writes, zero frames.
    expect(GroupTicks::mins($cid))->toBe(['read' => 0, 'delivered' => 0]);
    Event::assertNotDispatched(TicksUpdated::class);
});

it('degenerates to the last member own watermark when nobody else is current', function () {
    ['cid' => $cid, 'members' => $members, 'last_seq' => $seq] = groupAt(2, 5);

    DB::update(
        'UPDATE participants SET left_at = now() WHERE conversation_id = :cid AND user_id = :uid',
        ['cid' => $cid, 'uid' => $members[1]],
    );

    Event::fake([TicksUpdated::class]);

    // `others` aggregates over the empty set and yields one row of NULLs; LEAST ignores NULLs
    // in Postgres, so the MIN is this member's own watermark rather than NULL -- which would
    // otherwise make the comparison unanswerable and the frame carry nulls.
    app(AdvanceRead::class)->handle($cid, $members[0], $seq);

    expect(ticksPayloads())->toBe([['read_seq' => $seq, 'delivered_seq' => $seq]]);
});

it('leaves a DM read.update and delivered.update exactly as they were before groups', function () {
    ['ravi' => $ravi, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    foreach (range(1, 5) as $i) {
        send($ravi, $cid, "m{$i}")->assertStatus(201);
    }

    Event::fake([ReadUpdated::class, DeliveredUpdated::class, TicksUpdated::class]);

    app(AdvanceRead::class)->handle($cid, $ashaId, 5);

    $expect = function (object $event, string $type) use ($cid, $ashaId) {
        $frame = $event->broadcastWith();

        expect(array_keys($frame))->toBe(['v', 't', 'cid', 'd'])
            ->and($frame['v'])->toBe(1)
            ->and($frame['t'])->toBe($type)
            ->and($frame['cid'])->toBe((string) $cid)
            ->and(array_keys($frame['d']))->toBe(['user_id', 'seq', 'at'])
            ->and($frame['d']['user_id'])->toBe($ashaId)
            ->and($frame['d']['seq'])->toBe(5)
            ->and($frame['d']['at'])->toMatch('/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$/');

        return true;
    };

    Event::assertDispatched(ReadUpdated::class, fn (ReadUpdated $e) => $expect($e, 'read.update'));
    Event::assertDispatched(DeliveredUpdated::class, fn (DeliveredUpdated $e) => $expect($e, 'delivered.update'));
});

it('emits no ticks.update for a DM under any watermark operation', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    foreach (range(1, 5) as $i) {
        send($ravi, $cid, "m{$i}")->assertStatus(201);
    }

    Event::fake([TicksUpdated::class]);

    app(AdvanceDelivered::class)->handle($cid, $ashaId, 3);
    app(AdvanceRead::class)->handle($cid, $ashaId, 5);

    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/unread", ['d' => ['from_seq' => 2]])
        ->assertNoContent();

    Event::assertNotDispatched(TicksUpdated::class);
});
