<?php

declare(strict_types=1);

use App\Models\Conversation;
use App\Models\User;
use Illuminate\Support\Facades\DB;

const PHASE_1_CONVERSATION_KEYS = [
    'id', 'type', 'title', 'avatar_url', 'disappear_seconds', 'last_seq', 'last_rev', 'last_message_at',
    'last_message_preview', 'last_message_sender_id', 'unread_count', 'pinned',
    'muted_until', 'participants',
];

/** @var list<string> */
const PHASE_1_PARTICIPANT_KEYS = [
    'user_id', 'role', 'joined_at', 'last_read_seq', 'last_read_at',
    'last_delivered_seq', 'last_delivered_at',
];

it('carries only the requester own participant row for a group, plus the aggregate', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    signIn('asha@example.com', 'asha');
    signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    $row = conversationIn(delta($ravi), $cid);

    expect($row['participants'])->toHaveCount(1)
        ->and($row['participants'][0]['user_id'])->toBe((int) $raviUser->id)
        ->and($row['participants'][0]['role'])->toBe('admin')
        // The three rows are all there; two of them simply are not on the wire.
        ->and($row['member_count'])->toBe(3)
        ->and(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->count())->toBe(3)
        // Every initial member joins at 0 and the creator's own watermarks were advanced past
        // `group_created` by minting it, so the MIN is 0.
        ->and($row['min_read_seq'])->toBe(0)
        ->and($row['min_delivered_seq'])->toBe(0);

    // The wire SHAPE is unchanged -- an array of the same objects, one element instead of five
    // hundred -- which is why the client needs no parser change.
    expect(array_keys($row['participants'][0]))->toBe(PHASE_1_PARTICIPANT_KEYS);
});

it('keeps a DM row parseable by the oldest client, adding the aggregate and changing nothing else', function () {
    ['ravi' => $ravi, 'cid' => $cid, 'ravi_id' => $raviId, 'asha_id' => $ashaId] = pair();

    $row = conversationIn(delta($ravi), $cid);

    expect(array_values(array_diff(array_keys($row), [
        'member_count', 'min_read_seq', 'min_delivered_seq', 'folder_id', 'archived_at',
        'members_can_send', 'members_can_edit_info',
        'marked_unread',
    ])))
        ->toBe(PHASE_1_CONVERSATION_KEYS)
        ->and($row['type'])->toBe('dm')
        ->and(array_column($row['participants'], 'user_id'))->toBe([min($raviId, $ashaId), max($raviId, $ashaId)])
        ->and(array_keys($row['participants'][0]))->toBe(PHASE_1_PARTICIPANT_KEYS)
        // Computed for a DM too, with no CASE: two rows, and free.
        ->and($row['member_count'])->toBe(2);
});

it('keeps a row that CARRIES a draft parseable by the oldest client too', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/draft",
            ['draft' => 'half a sentence', 'updated_at' => '2026-09-04T09:30:15.250Z'])
        ->assertOk()->assertJsonPath('stored', true);

    $row = conversationIn(delta($ravi), $cid);

    expect(array_values(array_diff(array_keys($row), [
        'member_count', 'min_read_seq', 'min_delivered_seq', 'folder_id', 'archived_at',
        'members_can_send', 'members_can_edit_info', 'marked_unread',
        'draft', 'draft_updated_at',
    ])))
        ->toBe(PHASE_1_CONVERSATION_KEYS)
        ->and($row['draft'])->toBe('half a sentence')
        ->and($row['draft_updated_at'])->toBe('2026-09-04T09:30:15.250Z');
});

it('serialises a fifty-member group to the same payload as a three-member one', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    $small = Conversation::factory()->group($raviUser)->withMembers(2)->create();
    $large = Conversation::factory()->group($raviUser)->withMembers(49)->create();

    $payload = delta($ravi);

    $smallRow = conversationIn($payload, (int) $small->id);
    $largeRow = conversationIn($payload, (int) $large->id);

    // Constant in N: the size difference is the extra digits in `member_count` and an id, not
    // 47 more participant objects.
    $small = strlen((string) json_encode($smallRow));
    $large = strlen((string) json_encode($largeRow));

    expect($smallRow['participants'])->toHaveCount(1)
        ->and($largeRow['participants'])->toHaveCount(1)
        ->and($smallRow['member_count'])->toBe(3)
        ->and($largeRow['member_count'])->toBe(50)
        ->and(abs($large - $small))->toBeLessThan(20)
        ->and($large)->toBeLessThan(680)
        ->and($largeRow)->not->toHaveKey('draft')
        ->and($largeRow)->not->toHaveKey('draft_updated_at');
});

it('minimises the tick aggregate over every current participant including the requester', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['user' => $boUser] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    $seq = (int) send($ravi, $cid, 'kick-off at ten')->assertStatus(201)->json('d.seq');

    $mine = DB::table('participants')->where('conversation_id', $cid)->where('user_id', $raviUser->id)->first();

    expect((int) $mine->last_read_seq)->toBeGreaterThanOrEqual($seq)
        ->and((int) $mine->last_delivered_seq)->toBeGreaterThanOrEqual($seq);

    $recipientsMin = fn (string $column) => (int) DB::table('participants')
        ->where('conversation_id', $cid)->whereNull('left_at')
        ->where('user_id', '!=', $raviUser->id)->min($column);

    $row = conversationIn(delta($ravi), $cid);

    expect($row['min_read_seq'])->toBe(0)->toBe($recipientsMin('last_read_seq'))
        ->and($row['min_delivered_seq'])->toBe(0)->toBe($recipientsMin('last_delivered_seq'));

    // Every recipient catches up: the MIN over everyone still equals the MIN over the
    // recipients, because the sender was never below either of them.
    DB::table('participants')->where('conversation_id', $cid)
        ->update(['last_read_seq' => $seq, 'last_delivered_seq' => $seq]);

    $row = conversationIn(delta($ravi), $cid);

    expect($row['min_read_seq'])->toBe($seq)->toBe($recipientsMin('last_read_seq'))
        ->and($row['min_delivered_seq'])->toBe($seq)->toBe($recipientsMin('last_delivered_seq'));

    // A straggler drags it back down, and leaving takes them out of it again -- "a departure
    // cannot hold a message permanently below its own tick".
    DB::table('participants')->where('conversation_id', $cid)->where('user_id', $boUser->id)
        ->update(['last_read_seq' => 1, 'last_delivered_seq' => 1]);

    expect(conversationIn(delta($ravi), $cid)['min_read_seq'])->toBe(1);

    DB::table('participants')->where('conversation_id', $cid)->where('user_id', $boUser->id)
        ->update(['left_at' => now()]);

    $row = conversationIn(delta($ravi), $cid);

    expect($row['min_read_seq'])->toBe($seq)
        ->and($row['member_count'])->toBe(2)
        ->and((int) $ashaUser->id)->toBeGreaterThan(0);
});

it('converges an offline member on the current state in one row, not five replayed ones', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');
    ['user' => $boUser] = signIn('bo@example.com', 'bo_carter');
    signIn('carol@example.com', 'carol_p');
    signIn('dev@example.com', 'dev_singh');
    signIn('erin@example.com', 'erin_m');

    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    $cursor = agePriorState();

    foreach (['carol_p', 'dev_singh', 'erin_m'] as $username) {
        test()->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/participants", ['username' => $username])
            ->assertOk();
    }

    test()->withToken($ravi)->deleteJson("/api/v1/conversations/{$cid}/participants/{$boUser->id}")->assertNoContent();
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/title", ['title' => 'Sunday five-a-side'])
        ->assertNoContent();

    $payload = delta($asha, ['since' => $cursor]);

    // Five changes, one row, current state. The delta carries state, not a log: an absent
    // client is never asked to replay the intermediate memberships.
    expect(array_filter($payload['conversations'], fn (array $c) => $c['id'] === $cid))->toHaveCount(1);

    $row = conversationIn($payload, $cid);

    expect($row['title'])->toBe('Sunday five-a-side')
        ->and($row['member_count'])->toBe(5)
        ->and($payload['removed'])->not->toContain($cid);
});

it('reaches every member with a role change without any of them naming the conversation', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['token' => $bo] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    $cursor = agePriorState();

    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}/role", ['role' => 'admin'])
        ->assertNoContent();

    // The request carries a timestamp and nothing else -- no conversation id -- and every
    // current member is returned the row.
    foreach ([$ravi, $asha, $bo] as $token) {
        expect(conversationIn(delta($token, ['since' => $cursor]), $cid))->not->toBeNull();
    }

    // The promoted member's own row reports the new role; everyone else learns the roster from
    // `GET /conversations/{id}/participants`.
    expect(conversationIn(delta($asha, ['since' => $cursor]), $cid)['participants'][0]['role'])->toBe('admin');
});

it('advances both delta conditions in the change own transaction, with nothing running in between', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['token' => $carol] = signIn('carol@example.com', 'carol_p');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    // Asha is fully caught up on messages, so nothing in the MESSAGE feed can be what tells
    // her about this -- membership is conversation state.
    $cursor = agePriorState();

    test()->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/participants", ['username' => 'carol_p'])
        ->assertOk();

    $stale = fn (string $table, string $column, mixed $id) => DB::table($table)->where($column, $id)->value('updated_at');

    expect(conversationIn(delta($asha, ['since' => $cursor]), $cid))->not->toBeNull()
        // Condition 2: step 1 of the membership transaction touched the conversation, so every
        // current member's next delta returns it.
        ->and($stale('conversations', 'id', $cid))->toBeGreaterThan($cursor);

    // Condition 1: step 2 touched the added participant's own row, which is the only reason a
    // client holding no cursor for the conversation discovers it.
    expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', '!=', $ashaUser->id)
        ->whereNull('left_at')->where('updated_at', '>', $cursor)->count())->toBeGreaterThan(0)
        ->and(conversationIn(delta($carol, ['since' => $cursor]), $cid))->not->toBeNull();
});

it('names a removed member conversation in removed, and distinguishes it from unchanged', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    $cursor = agePriorState();

    // A second conversation of Asha's that nothing touches. "Unchanged" must be absent from
    // BOTH arrays; "removed" must be in exactly one of them.
    $saved = (int) DB::table('participants')->where('user_id', $ashaUser->id)
        ->where('conversation_id', '!=', $cid)->value('conversation_id');

    test()->withToken($ravi)->deleteJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}")
        ->assertNoContent();

    $payload = delta($asha, ['since' => $cursor]);

    expect($payload['removed'])->toBe([$cid])
        ->and(conversationIn($payload, $cid))->toBeNull()
        ->and(conversationIn($payload, $saved))->toBeNull();
});

it('names a leaver own conversation in removed on their other devices', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    $cursor = agePriorState();

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    // Leaving and being removed are one event here: the leaver's own row has `left_at` set, so
    // their second device cascades through the same path with no "you left" local state to
    // invent.
    expect(delta($asha, ['since' => $cursor])['removed'])->toBe([$cid])
        ->and(delta($ravi, ['since' => $cursor])['removed'])->toBe([]);
});

it('returns a remove-then-re-add in the page and not in removed', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    $cursor = agePriorState();

    test()->withToken($ravi)->deleteJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}")
        ->assertNoContent();
    test()->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/participants", ['username' => 'asha'])
        ->assertOk();

    $payload = delta($asha, ['since' => $cursor]);

    // `left_at` is null again so the removed query misses it, and the page contains it -- but
    // the array_diff is what makes the client's order of application irrelevant even when both
    // could name it.
    expect($payload['removed'])->toBe([])
        ->and(conversationIn($payload, $cid))->not->toBeNull()
        ->and(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->count())
        ->toBe(1);
});

it('reports the removed user cursor as dropped while still serving three others', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $group = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    $others = [];

    foreach (['x' => 'peer_x', 'y' => 'peer_y', 'z' => 'peer_z'] as $mailbox => $username) {
        ['user' => $peer] = signIn("{$mailbox}@example.com", $username);

        $others[] = (int) test()->withToken($asha)
            ->postJson('/api/v1/conversations', ['peer_user_id' => $peer->id])->json('conversation.id');
    }

    test()->withToken($ravi)->deleteJson("/api/v1/conversations/{$group}/participants/{$ashaUser->id}")
        ->assertNoContent();

    $cursors = array_fill_keys([$group, ...$others], 0);

    $payload = sync($asha, $cursors);

    expect($payload['d']['dropped'])->toBe([$group])
        ->and(batchFor($payload, $group))->toBeNull();

    foreach ($others as $cid) {
        expect(batchFor($payload, $cid))->not->toBeNull();
    }
});

it('leaves the group counters and the remaining members history untouched by a removal', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['token' => $bo] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    $seq = (int) send($asha, $cid, 'I brought the cones')->assertStatus(201)->json('d.seq');

    $before = (array) DB::table('conversations')->where('id', $cid)->first(['last_seq', 'last_rev']);

    test()->withToken($ravi)->deleteJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}")
        ->assertNoContent();

    $after = (array) DB::table('conversations')->where('id', $cid)->first(['last_seq', 'last_rev']);

    // Dropping is local reconciliation on the removed user's devices. The removal itself
    // minted a system message, so the counters advanced by exactly that one message and by
    // nothing to do with the removed user.
    expect((int) $after['last_seq'])->toBe((int) $before['last_seq'] + 1)
        ->and((int) $after['last_rev'])->toBe((int) $before['last_rev'] + 1);

    $batch = batchFor(sync($bo, [$cid => 0]), $cid);

    $mine = array_values(array_filter($batch['messages'], fn (array $m) => $m['seq'] === $seq));

    expect($mine)->toHaveCount(1)
        ->and($mine[0]['sender_id'])->toBe((int) $ashaUser->id)
        ->and($mine[0]['body'])->toBe('I brought the cones')
        ->and(User::query()->whereKey($ashaUser->id)->exists())->toBeTrue();
});
