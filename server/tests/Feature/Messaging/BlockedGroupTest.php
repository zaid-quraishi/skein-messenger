<?php

declare(strict_types=1);

use App\Events\ReadUpdated;
use App\Events\TicksUpdated;
use App\Events\TypingChanged;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;

/**
 * Two users who have blocked EACH OTHER, plus a group they both belong to and the DM they also
 * share -- so every claim below is made against a pair for whom the block is live in both
 * directions at once.
 *
 * @return array{ravi: string, asha: string, ravi_id: int, asha_id: int, cid: int, group: int}
 */
function blockedGroupPair(int $dmHistory = 0): array
{
    $pair = pair();

    $group = (int) createGroup($pair['ravi'], ['asha'])->assertCreated()->json('conversation.id');

    // Optional DM history, sent BEFORE the block, so the receipt assertions below have a
    // frontier to advance towards in the one conversation whose sends the block actually
    // refuses.
    for ($i = 0; $i < $dmHistory; $i++) {
        send($i % 2 === 0 ? $pair['ravi'] : $pair['asha'], $pair['cid'], "history {$i}")->assertCreated();
    }

    test()->withToken($pair['ravi'])->putJson("/api/v1/blocks/{$pair['asha_id']}")->assertNoContent();
    test()->withToken($pair['asha'])->putJson("/api/v1/blocks/{$pair['ravi_id']}")->assertNoContent();

    // The DM is refused in both directions, which is what makes the group assertions below
    // mean something: the block is live, not merely recorded.
    send($pair['ravi'], $pair['cid'], 'dm')->assertNotFound();
    send($pair['asha'], $pair['cid'], 'dm')->assertNotFound();

    return $pair + ['group' => $group];
}

/** Every participant row in the system, ordered -- the membership fingerprint. */
function blockedGroupMembership(): array
{
    return DB::table('participants')
        ->orderBy('conversation_id')->orderBy('user_id')
        ->get()
        ->map(fn ($row) => (array) $row)
        ->all();
}

it('lets two users who have blocked each other send into a shared group and both receive both', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'group' => $group] = blockedGroupPair();

    send($ravi, $group, 'from ravi')->assertCreated();
    send($asha, $group, 'from asha')->assertCreated();

    /*
     * Both accepted, and -- the part that matters -- BOTH VISIBLE TO BOTH. A suppressed group
     * message would be a `seq` one participant could never read, in a spine everybody else
     * reads in full.
     */
    $bodies = fn (string $token) => collect(batchFor(sync($token, [$group => 0]), $group)['messages'])
        ->reject(fn (array $row) => $row['type'] === 'system')
        ->pluck('body')->values()->all();

    expect($bodies($ravi))->toBe(['from ravi', 'from asha'])
        ->and($bodies($asha))->toBe(['from ravi', 'from asha']);

    // And no hole: the group's system message plus the two sends, contiguous.
    $seqs = DB::table('messages')->where('conversation_id', $group)
        ->orderBy('seq')->pluck('seq')->map(fn ($s) => (int) $s)->all();

    expect($seqs)->toBe(range(1, count($seqs)));
});

it('creates, removes and alters no participant record anywhere', function () {
    $pair = pair();
    $group = (int) createGroup($pair['ravi'], ['asha'])->assertCreated()->json('conversation.id');

    $before = blockedGroupMembership();

    test()->withToken($pair['ravi'])->putJson("/api/v1/blocks/{$pair['asha_id']}")->assertNoContent();
    test()->withToken($pair['asha'])->putJson("/api/v1/blocks/{$pair['ravi_id']}")->assertNoContent();

    /*
     * BLOCKING IS NOT A MEMBERSHIP OPERATION. Every participant row in the database,
     * byte-identical -- not just this group's, because "does not affect a conversation the
     * blocker does not control" is a claim about all of them. Roles, `left_at`, watermarks and
     * `updated_at` are all in the comparison.
     */
    expect(blockedGroupMembership())->toBe($before);

    // Unblocking is equally inert.
    test()->withToken($pair['ravi'])->deleteJson("/api/v1/blocks/{$pair['asha_id']}")->assertNoContent();

    expect(blockedGroupMembership())->toBe($before);
});

it('leaves each user on the other roster and in the other member list', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $me, 'asha_id' => $her, 'group' => $group] = blockedGroupPair();

    $roster = fn (string $token) => collect(
        test()->withToken($token)->getJson("/api/v1/conversations/{$group}/participants")
            ->assertOk()->json('participants')
    )->pluck('user_id')->sort()->values()->all();

    $expected = collect([$me, $her])->sort()->values()->all();

    // Neither disappears from the other's view of the membership, and the user records naming
    // them are still delivered.
    expect($roster($ravi))->toBe($expected)
        ->and($roster($asha))->toBe($expected);

    $users = fn (string $token) => collect(
        test()->withToken($token)->getJson("/api/v1/conversations/{$group}/participants")
            ->assertOk()->json('users')
    )->pluck('id')->sort()->values()->all();

    expect($users($ravi))->toBe($expected)
        ->and($users($asha))->toBe($expected);
});

/*
 * The recorded accepted gaps
 *
 * Not suppressed in v1, deliberately. Typing and receipts are ephemeral broadcasts and
 * watermark fan-outs on paths that know nothing about user pairs; teaching them would mean a
 * block lookup on the two highest-frequency events in the system, to hide a signal that a
 * refused send already makes moot. These tests exist so that decision is visible and reversing
 * it is a deliberate act.
 */

it('suppresses no typing indicator in either direction, in a group or a DM', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $me, 'asha_id' => $her,
        'cid' => $cid, 'group' => $group] = blockedGroupPair();

    Event::fake([TypingChanged::class]);

    foreach ([$group, $cid] as $conversationId) {
        test()->withToken($ravi)->postJson("/api/v1/conversations/{$conversationId}/typing", ['on' => true])
            ->assertNoContent();
        test()->withToken($asha)->postJson("/api/v1/conversations/{$conversationId}/typing", ['on' => true])
            ->assertNoContent();

        // ACCEPTED GAP: each still reaches the other, including in the DM whose sends are
        // refused in both directions.
        Event::assertDispatched(TypingChanged::class, fn (TypingChanged $e) => $e->conversationId === $conversationId
            && $e->actorId === $me
            && in_array($her, $e->userIds, true));

        Event::assertDispatched(TypingChanged::class, fn (TypingChanged $e) => $e->conversationId === $conversationId
            && $e->actorId === $her
            && in_array($me, $e->userIds, true));
    }
});

it('suppresses no receipt in either direction of a blocked DM', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $me, 'asha_id' => $her, 'cid' => $cid]
        = blockedGroupPair(dmHistory: 2);

    $seq = (int) DB::table('conversations')->where('id', $cid)->value('last_seq');

    /*
     * Both watermarks to the floor, so each advance below is a real write. The send path
     * advances the SENDER's own watermark (`SendMessage` step 3), so without the reset
     * whichever party sent last is already at the frontier and their advance is a silent no-op
     * -- which would assert nothing. Same reason `GroupTicksTest::groupAt()` resets, stated
     * again here because a test that quietly asserts nothing is worse than no test.
     */
    DB::update(
        'UPDATE participants SET last_read_seq = 0, last_delivered_seq = 0 WHERE conversation_id = :cid',
        ['cid' => $cid],
    );

    Event::fake([ReadUpdated::class]);

    test()->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['seq' => $seq])->assertNoContent();
    test()->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/read", ['seq' => $seq])->assertNoContent();

    /*
     * ACCEPTED GAP: the per-user read receipt is fanned out TO THE BLOCKED PARTY, both ways,
     * in the very conversation whose sends are refused. A user who has blocked someone still
     * tells them when they read their old messages.
     */
    Event::assertDispatched(ReadUpdated::class, fn (ReadUpdated $e) => $e->conversationId === $cid
        && $e->payload['user_id'] === $her
        && in_array($me, $e->userIds, true));

    Event::assertDispatched(ReadUpdated::class, fn (ReadUpdated $e) => $e->conversationId === $cid
        && $e->payload['user_id'] === $me
        && in_array($her, $e->userIds, true));

    $watermarks = DB::table('participants')->where('conversation_id', $cid)
        ->orderBy('user_id')->pluck('last_read_seq')->map(fn ($s) => (int) $s)->all();

    expect($watermarks)->toBe([$seq, $seq]);
});

it('suppresses no watermark propagation in a group the blocked pair share', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'group' => $group] = blockedGroupPair();

    send($ravi, $group, 'read this')->assertCreated();
    $seq = (int) DB::table('conversations')->where('id', $group)->value('last_seq');

    DB::update(
        'UPDATE participants SET last_read_seq = 0, last_delivered_seq = 0 WHERE conversation_id = :cid',
        ['cid' => $group],
    );

    Event::fake([TicksUpdated::class]);

    test()->withToken($asha)->postJson("/api/v1/conversations/{$group}/read", ['seq' => $seq])->assertNoContent();
    test()->withToken($ravi)->postJson("/api/v1/conversations/{$group}/read", ['seq' => $seq])->assertNoContent();

    // ACCEPTED GAP: the aggregate crossed and was broadcast, with the blocked pair counted in
    // it exactly as any other members would be.
    Event::assertDispatched(TicksUpdated::class, fn (TicksUpdated $e) => $e->conversationId === $group);

    $watermarks = DB::table('participants')->where('conversation_id', $group)
        ->orderBy('user_id')->pluck('last_read_seq')->map(fn ($s) => (int) $s)->all();

    expect($watermarks)->toBe([$seq, $seq]);
});
