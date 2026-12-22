<?php

declare(strict_types=1);

use App\Models\Conversation;
use Illuminate\Support\Facades\DB;

it('serves a 900-row group at since_rev 0 without the client naming it, bounded by the limit', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $carol] = signIn('carol@example.com', 'carol_p');

    // group_created at seq 1, then 898 messages: last_seq 899.
    $group = Conversation::factory()->group($raviUser)->withMessages(898)->create();
    $cid = (int) $group->id;

    // The 900th row is the `member_added` the addition mints.
    test()->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/participants", ['username' => 'carol_p'])
        ->assertOk();

    expect((int) DB::table('conversations')->where('id', $cid)->value('last_seq'))->toBe(900)
        ->and(DB::table('messages')->where('conversation_id', $cid)->count())->toBe(900);

    // Carol holds no cursor for it. She cannot: she has never seen it.
    $batch = batchFor(sync($carol, [], limit: 200), $cid);

    expect($batch)->not->toBeNull()
        ->and($batch['messages'])->toHaveCount(200)
        ->and($batch['has_more'])->toBeTrue()
        // History from before she joined, at its original seq -- not withheld, not elided, and
        // not renumbered.
        ->and($batch['messages'][0]['seq'])->toBe(1)
        ->and($batch['last_seq'])->toBe(900)
        ->and($batch['last_rev'])->toBe($batch['messages'][199]['rev'])
        ->and($batch['last_rev'])->toBeLessThan(900);
});

it('completes a three-row group in one batch with has_more false', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $carol] = signIn('carol@example.com', 'carol_p');

    // group_created plus one message: 2 rows, plus the member_added that carries Carol in
    // makes 3.
    $group = Conversation::factory()->group($raviUser)->withMessages(1)->create();
    $cid = (int) $group->id;

    test()->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/participants", ['username' => 'carol_p'])
        ->assertOk();

    $batch = batchFor(sync($carol, [], limit: 200), $cid);

    expect($batch['messages'])->toHaveCount(3)
        ->and($batch['has_more'])->toBeFalse()
        ->and($batch['last_rev'])->toBe(3)
        ->and($batch['last_seq'])->toBe(3);
});

it('discovers the group through the conversation delta, from which the cursor is synthesised', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $carol, 'user' => $carolUser] = signIn('carol@example.com', 'carol_p');

    $group = Conversation::factory()->group($raviUser)->withMessages(4)->create();
    $cid = (int) $group->id;

    $cursor = agePriorState();

    test()->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/participants", ['username' => 'carol_p'])
        ->assertOk();

    $payload = delta($carol, ['since' => $cursor]);
    $row = conversationIn($payload, $cid);

    /*
     * The profiles of the participants the conversation NAMES ride along, even though none of
     * them changed since the cursor -- a first-sight conversation would otherwise render
     * unnamed forever.
     */
    expect(array_column($payload['users'], 'id'))->toContain((int) $carolUser->id);

    expect(test()->withToken($carol)->getJson("/api/v1/conversations/{$cid}/participants")
        ->assertOk()->json('users'))->toHaveCount(2);

    // In full, with its current revision, without Carol having named it -- the delta is driven
    // by her own participation, which the addition created.
    expect($row)->not->toBeNull()
        ->and($row['type'])->toBe('group')
        ->and($row['title'])->toBe('Sunday football')
        ->and($row['last_rev'])->toBe((int) DB::table('conversations')->where('id', $cid)->value('last_rev'))
        ->and($row['participants'][0]['role'])->toBe('member');

    // From that row the client synthesises since_rev 0 and drains it.
    $batch = batchFor(sync($carol, [$cid => 0], limit: 200), $cid);

    expect($batch['messages'])->toHaveCount(6)
        ->and($batch['has_more'])->toBeFalse();
});
