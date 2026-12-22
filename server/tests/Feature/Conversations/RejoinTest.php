<?php

declare(strict_types=1);

use App\Models\Conversation;
use Illuminate\Support\Facades\DB;

it('reuses the one participant record and resets left_at, joined_at and role', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['token' => $bo] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    // An admin who leaves and returns must return as a member: only an explicit promotion
    // grants the role.
    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}/role", ['role' => 'admin'])
        ->assertNoContent();

    $joinedFirst = DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->value('joined_at');

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->value('left_at'))
        ->not->toBeNull();

    test()->withToken($bo)
        ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => 'asha'])
        ->assertOk();

    $row = DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->get();

    expect($row)->toHaveCount(1)
        ->and($row[0]->left_at)->toBeNull()
        ->and($row[0]->role)->toBe('member')
        ->and($row[0]->joined_at)->not->toBe($joinedFirst)
        ->and(collect(systemEvents($cid))->pluck('k')->all())
        ->toBe(['group_created', 'member_promoted', 'member_left', 'member_added']);
});

it('carries both watermarks across leaving and returning', function () {
    ['user' => $raviUser, 'token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser, 'token' => $asha] = signIn('asha@example.com', 'asha');

    // seq 1 is group_created, 2..121 are messages, so a read watermark of 120 is a real
    // reading position rather than a number written into a column.
    $conversation = Conversation::factory()->group($raviUser, $ashaUser)->withMessages(120)->create();
    $cid = (int) $conversation->id;

    test()->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['seq' => 120])->assertNoContent();

    $delivered = (int) DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->value('last_delivered_seq');

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    foreach (range(1, 40) as $i) {
        send($ravi, $cid, "while you were away {$i}")->assertSuccessful();
    }

    test()->withToken($ravi)
        ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => 'asha'])
        ->assertOk();

    $row = DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->first();

    expect((int) $row->last_read_seq)->toBe(120)
        ->and((int) $row->last_delivered_seq)->toBeGreaterThanOrEqual($delivered);

    // Unread reflects everything above 120, including the messages sent while they were absent
    // and the two membership events: 121 + member_left + 40 messages + member_added = 163.
    $delta = test()->withToken($asha)->getJson('/api/v1/conversations')->assertOk()->json();

    expect(conversationIn($delta, $cid)['last_seq'])->toBe(163)
        ->and(conversationIn($delta, $cid)['unread_count'])->toBe(43);
});

it('makes a returning member the newest for succession purposes', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['user' => $boUser] = signIn('bo@example.com', 'bo_carter');
    ['user' => $caraUser] = signIn('cara@example.com', 'cara_m');

    // All four rows share one joined_at to the microsecond, exactly as production writes them,
    // so tenure order is decided by the user_id tie-break -- and Asha holds the lowest id of
    // the three members.
    $cid = (int) createGroup($ravi, ['asha', 'bo_carter', 'cara_m'])
        ->assertStatus(201)->json('conversation.id');

    expect((int) $ashaUser->id)->toBeLessThan((int) $boUser->id)
        ->and((int) $boUser->id)->toBeLessThan((int) $caraUser->id);

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();
    test()->withToken($ravi)
        ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => 'asha'])
        ->assertOk();

    $joined = DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')
        ->pluck('joined_at', 'user_id');

    foreach ($joined as $userId => $at) {
        if ((int) $userId !== (int) $ashaUser->id) {
            expect($at)->toBeLessThan($joined[$ashaUser->id]);
        }
    }

    // Succession therefore skips the returning member entirely, even though the tie-break
    // would otherwise have picked her first.
    test()->withToken($ravi)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    $promoted = DB::table('participants')->where('conversation_id', $cid)
        ->where('role', 'admin')->whereNull('left_at')->value('user_id');

    expect((int) $promoted)->toBe((int) $boUser->id);
});
