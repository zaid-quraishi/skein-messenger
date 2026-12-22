<?php

declare(strict_types=1);

use App\Models\User;
use Illuminate\Support\Facades\DB;

it('lets an admin remove a member, retaining the record and naming both parties', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    test()->withToken($ravi)
        ->deleteJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}")
        ->assertNoContent();

    $row = DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->first();

    // Retained with its ended-membership marker set, never deleted: their messages stay
    // attributed and the row is what makes the departure reportable to their own devices.
    expect($row)->not->toBeNull()
        ->and($row->left_at)->not->toBeNull()
        ->and(systemEvents($cid)[1])
        ->toBe(['seq' => 2, 'k' => 'member_removed', 'a' => (int) $raviUser->id, 't' => [(int) $ashaUser->id]]);
});

it('refuses a removal by a member, distinguishably from a non-participant', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');
    ['token' => $outsider] = signIn('bo@example.com', 'bo_carter');
    $victim = User::factory()->create();

    $cid = (int) createGroup($ravi, ['asha', $victim->username])->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    // A member holds the roster and their own role already, so there is nothing to conceal --
    // and a client should be able to say WHY it was refused.
    test()->withToken($asha)
        ->deleteJson("/api/v1/conversations/{$cid}/participants/{$victim->id}")
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.role', ['admin_required']);

    // A non-participant learns nothing at all, and the two refusals differ.
    test()->withToken($outsider)
        ->deleteJson("/api/v1/conversations/{$cid}/participants/{$victim->id}")
        ->assertStatus(404)
        ->assertJsonPath('error.code', 'not_found');

    expect(groupState($cid))->toBe($before);
});

it('refuses a self-targeted removal and mints neither removal nor departure', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    test()->withToken($ravi)
        ->deleteJson("/api/v1/conversations/{$cid}/participants/{$raviUser->id}")
        ->assertStatus(422)
        ->assertJsonPath('error.fields.user_id', ['use_leave']);

    expect(groupState($cid))->toBe($before)
        ->and(collect(systemEvents($cid))->whereIn('k', ['member_removed', 'member_left']))->toHaveCount(0)
        ->and($ashaUser->id)->toBeGreaterThan(0);
});

it('succeeds changing nothing when the target already left or was never a member', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    $stranger = User::factory()->create();

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    $before = groupState($cid);

    foreach ([$ashaUser->id, $stranger->id] as $target) {
        test()->withToken($ravi)
            ->deleteJson("/api/v1/conversations/{$cid}/participants/{$target}")
            ->assertNoContent();
    }

    // A retry is always safe: nothing created, nothing modified, nothing minted.
    expect(groupState($cid))->toBe($before)
        ->and(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $stranger->id)->exists())
        ->toBeFalse();
});

it('lets an admin remove another admin while one remains', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}/role", ['role' => 'admin'])
        ->assertNoContent();

    // Admins are peers, so an absent or compromised administrator cannot make a group
    // permanently unadministrable.
    test()->withToken($ravi)
        ->deleteJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}")
        ->assertNoContent();

    expect(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->where('role', 'admin')->count())
        ->toBe(1);
});
