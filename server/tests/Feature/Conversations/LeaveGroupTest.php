<?php

declare(strict_types=1);

use App\Models\User;
use Illuminate\Support\Facades\DB;

it('lets a member leave and keeps their messages attributed to them', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    send($asha, $cid, 'see you all later')->assertSuccessful();

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->value('left_at'))
        ->not->toBeNull()
        ->and(DB::table('messages')->where('conversation_id', $cid)->where('body', 'see you all later')->value('sender_id'))
        ->toBe((int) $ashaUser->id)
        ->and(systemEvents($cid)[1])
        ->toBe(['seq' => 3, 'k' => 'member_left', 'a' => (int) $ashaUser->id]);
});

it('does not advance the leaver watermark', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    $before = (int) DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->value('last_read_seq');

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    // Their membership ended as part of the same change, so no advance happens -- and the
    // operation succeeds regardless.
    expect((int) DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->value('last_read_seq'))
        ->toBe($before)
        ->and((int) DB::table('conversations')->where('id', $cid)->value('last_seq'))->toBe(2);
});

it('promotes nobody when one of two admins leaves', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['user' => $boUser] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}/role", ['role' => 'admin'])
        ->assertNoContent();

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    expect(collect(systemEvents($cid))->pluck('k')->all())
        ->toBe(['group_created', 'member_promoted', 'member_left'])
        ->and(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $boUser->id)->value('role'))
        ->toBe('member');
});

it('refuses a second leave as a nonexistent conversation and mints nothing', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    $before = groupState($cid);

    $again = test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me");
    $nothing = test()->withToken($asha)->deleteJson('/api/v1/conversations/999999/participants/me');

    $again->assertStatus(404)->assertJsonPath('error.code', 'not_found');

    expect($again->getContent())->toBe($nothing->getContent())
        ->and(groupState($cid))->toBe($before);
});

it('promotes the longest-standing remaining participant when the last admin leaves', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['user' => $boUser] = signIn('bo@example.com', 'bo_carter');

    // Six others, of whom Asha and Bo were there from the start and four arrived afterwards --
    // so tenure, not id, decides.
    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    foreach (User::factory()->count(4)->create() as $later) {
        test()->withToken($asha)
            ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => $later->username])
            ->assertOk();
    }

    $lastSeq = (int) DB::table('conversations')->where('id', $cid)->value('last_seq');

    test()->withToken($ravi)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    $events = collect(systemEvents($cid))->whereIn('k', ['member_left', 'member_promoted'])->values();

    // Two facts, two system messages, each holding its own seq, in the one deterministic order
    // -- departure then promotion.
    expect($events[0])->toBe(['seq' => $lastSeq + 1, 'k' => 'member_left', 'a' => (int) $raviUser->id])
        ->and($events[1])->toBe([
            'seq' => $lastSeq + 2,
            'k' => 'member_promoted',
            // The server acted; nobody performed it.
            'a' => null,
            't' => [(int) $ashaUser->id],
            'r' => 'admin',
        ])
        ->and(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->value('role'))
        ->toBe('admin')
        ->and(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->where('role', 'admin')->count())
        ->toBe(1)
        ->and($boUser->id)->toBeGreaterThan(0);
});

it('breaks a joined_at tie by the lowest user id, repeatably', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    $members = User::factory()->count(10)->create();
    $lowest = (int) $members->min('id');

    // Two identical groups: ten members written in one insert each, so all ten joined_at
    // values tie to the microsecond in both. Without the second sort key the successor would
    // be whatever the planner returned first, and the two runs would be free to disagree.
    foreach ([1, 2] as $round) {
        $cid = (int) createGroup($ravi, $members->pluck('username')->all(), "Round {$round}")
            ->assertStatus(201)->json('conversation.id');

        expect(DB::table('participants')->where('conversation_id', $cid)->distinct()->count('joined_at'))->toBe(1);

        test()->withToken($ravi)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

        expect((int) DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->where('role', 'admin')->value('user_id'))
            ->toBe($lowest);
    }
});
