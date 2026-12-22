<?php

declare(strict_types=1);

use App\Models\User;
use Illuminate\Support\Facades\DB;

it('promotes a member, who may then perform admin-only operations', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    $victim = User::factory()->create();

    $cid = (int) createGroup($ravi, ['asha', $victim->username])->assertStatus(201)->json('conversation.id');

    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}/role", ['role' => 'admin'])
        ->assertNoContent();

    expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->value('role'))
        ->toBe('admin')
        ->and(systemEvents($cid)[1])->toBe([
            'seq' => 2,
            'k' => 'member_promoted',
            'a' => (int) $raviUser->id,
            't' => [(int) $ashaUser->id],
            'r' => 'admin',
        ]);

    test()->withToken($asha)
        ->deleteJson("/api/v1/conversations/{$cid}/participants/{$victim->id}")
        ->assertNoContent();
});

it('lets an admin demote another admin, who then loses the capability', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    $victim = User::factory()->create();

    $cid = (int) createGroup($ravi, ['asha', $victim->username])->assertStatus(201)->json('conversation.id');

    foreach (['admin', 'member'] as $role) {
        test()->withToken($ravi)
            ->putJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}/role", ['role' => $role])
            ->assertNoContent();
    }

    expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->value('role'))
        ->toBe('member')
        ->and(systemEvents($cid)[2])->toBe([
            'seq' => 3,
            'k' => 'member_demoted',
            'a' => (int) $raviUser->id,
            't' => [(int) $ashaUser->id],
            'r' => 'member',
        ]);

    test()->withToken($asha)
        ->deleteJson("/api/v1/conversations/{$cid}/participants/{$victim->id}")
        ->assertStatus(422)
        ->assertJsonPath('error.fields.role', ['admin_required']);
});

it('refuses a member promoting or demoting anyone, including themselves', function (string $role, string $who) {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['user' => $boUser] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    $target = $who === 'self' ? $ashaUser->id : $boUser->id;

    test()->withToken($asha)
        ->putJson("/api/v1/conversations/{$cid}/participants/{$target}/role", ['role' => $role])
        ->assertStatus(422)
        ->assertJsonPath('error.fields.role', ['admin_required']);

    expect(groupState($cid))->toBe($before);
})->with([
    'promote another' => ['admin', 'other'],
    'promote self' => ['admin', 'self'],
    'demote another' => ['member', 'other'],
    'demote self' => ['member', 'self'],
]);

it('makes a redundant promote and a redundant demote free no-ops', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    // The guarded write's `role <> :role` matches nothing, so step 1's allocation rolls back
    // with it.
    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/participants/{$raviUser->id}/role", ['role' => 'admin'])
        ->assertNoContent();

    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}/role", ['role' => 'member'])
        ->assertNoContent();

    expect(groupState($cid))->toBe($before)
        ->and(systemEvents($cid))->toHaveCount(1);
});

it('refuses the last admin demoting themselves', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    // Refused rather than auto-promoting a successor: succession on leave is unavoidable,
    // succession on self-demotion promotes somebody who never asked, and the remedy is one
    // tap.
    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/participants/{$raviUser->id}/role", ['role' => 'member'])
        ->assertStatus(422)
        ->assertJsonPath('error.fields.role', ['last_admin']);

    expect(groupState($cid))->toBe($before);

    // The remedy, and then the demotion goes through.
    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}/role", ['role' => 'admin'])
        ->assertNoContent();

    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/participants/{$raviUser->id}/role", ['role' => 'member'])
        ->assertNoContent();

    expect(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->where('role', 'admin')->count())
        ->toBe(1);
});

it('carries a role change to every current participant through the delta', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['token' => $bo] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    // Bo never made a request while the change happened -- the "offline at the time" case is
    // exactly a delta fetched afterwards from an older cursor.
    $since = urlencode(now()->subMinute()->toIso8601String());

    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}/role", ['role' => 'admin'])
        ->assertNoContent();

    foreach ([$asha, $bo] as $token) {
        $delta = test()->withToken($token)->getJson("/api/v1/conversations?since={$since}")->assertOk()->json();

        expect(conversationIn($delta, $cid))->not->toBeNull();
    }

    // The role itself is on Asha's own participant row, which is the row every group
    // serialisation is guaranteed to carry.
    $delta = test()->withToken($asha)->getJson("/api/v1/conversations?since={$since}")->assertOk()->json();
    $mine = collect(conversationIn($delta, $cid)['participants'])->firstWhere('user_id', (int) $ashaUser->id);

    expect($mine['role'])->toBe('admin');
});
