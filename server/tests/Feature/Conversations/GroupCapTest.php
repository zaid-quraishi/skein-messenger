<?php

declare(strict_types=1);

use App\Models\Conversation;
use App\Models\User;
use Illuminate\Support\Facades\DB;

it('refuses one more add to a group at the cap, and mints nothing', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    $newcomer = User::factory()->create();

    // Creator plus 499 = exactly the cap.
    $cid = (int) Conversation::factory()->group($raviUser)->withMembers(499)->create()->id;

    expect(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->count())->toBe(500);

    $before = groupState($cid);

    test()->withToken($ravi)
        ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => $newcomer->username])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        // Permanent, so a client outbox drops it, and it names the limit so the client renders
        // an accurate message without hard-coding 500.
        ->assertJsonPath('error.fields.username', ['group_full']);

    expect(groupState($cid))->toBe($before)
        ->and(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $newcomer->id)->exists())
        ->toBeFalse();
});

it('lets an add succeed again once a member has left', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    $newcomer = User::factory()->create();

    // Creator + Asha + 498 = 500.
    $cid = (int) Conversation::factory()->group($raviUser, $ashaUser)->withMembers(498)->create()->id;

    expect(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->count())->toBe(500);

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    // Members who have left do not count: the departed row is still there, and the cap counts
    // current membership rather than rows.
    expect(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->count())->toBe(499)
        ->and(DB::table('participants')->where('conversation_id', $cid)->count())->toBe(500);

    test()->withToken($ravi)
        ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => $newcomer->username])
        ->assertOk();

    expect(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->count())->toBe(500);
});

it('resolves two adds against a 499-member group to one success and one cap rejection', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    $first = User::factory()->create();
    $second = User::factory()->create();

    // Creator + 498 = 499, one place left.
    $cid = (int) Conversation::factory()->group($raviUser)->withMembers(498)->create()->id;

    expect(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->count())->toBe(499);

    $outcomes = collect([$first, $second])->map(fn (User $user) => test()->withToken($ravi)
        ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => $user->username])
        ->getStatusCode());

    // Sequential here -- a feature test shares one connection. The interleaved version is
    // tests/Concurrency/GroupMembershipIntegrityTest.
    expect($outcomes->all())->toBe([200, 422])
        ->and(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->count())->toBe(500)
        ->and(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $second->id)->exists())
        ->toBeFalse();
});

it('still lets a redundant add of an existing member succeed at the cap', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) Conversation::factory()->group($raviUser, $ashaUser)->withMembers(498)->create()->id;
    $before = groupState($cid);

    // A retry after a lost response must stay safe even when the group has since filled up, so
    // the cap check excludes a target who is already current.
    test()->withToken($ravi)
        ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => 'asha'])
        ->assertOk();

    expect(groupState($cid))->toBe($before);
});
