<?php

declare(strict_types=1);

use App\Models\User;
use Illuminate\Support\Facades\DB;

it('answers every group route on a DM exactly as it answers a nonexistent id', function () {
    ['ravi' => $ravi, 'asha_id' => $ashaId, 'cid' => $dm] = pair();
    $newcomer = User::factory()->create();

    $before = groupState($dm);

    $cases = [
        'add' => fn (int $id) => test()->withToken($ravi)
            ->postJson("/api/v1/conversations/{$id}/participants", ['username' => $newcomer->username]),
        'remove' => fn (int $id) => test()->withToken($ravi)
            ->deleteJson("/api/v1/conversations/{$id}/participants/{$ashaId}"),
        'leave' => fn (int $id) => test()->withToken($ravi)
            ->deleteJson("/api/v1/conversations/{$id}/participants/me"),
        'role' => fn (int $id) => test()->withToken($ravi)
            ->putJson("/api/v1/conversations/{$id}/participants/{$ashaId}/role", ['role' => 'admin']),
        'title' => fn (int $id) => test()->withToken($ravi)
            ->putJson("/api/v1/conversations/{$id}/title", ['title' => 'Not allowed']),
        'avatar' => fn (int $id) => test()->withToken($ravi)
            ->putJson("/api/v1/conversations/{$id}/avatar", ['avatar_url' => mintedAvatarUrl('x')]),
    ];

    foreach ($cases as $name => $call) {
        $onDm = $call($dm);
        $onNothing = $call(999999);

        $onDm->assertStatus(404)->assertJsonPath('error.code', 'not_found');

        expect($onDm->getContent())->toBe($onNothing->getContent(), "{$name} discloses that the id names a DM");
    }

    expect(groupState($dm))->toBe($before);
});

it('writes no role, title or avatar on a DM by any route', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $dm] = pair();

    test()->withToken($ravi)->putJson("/api/v1/conversations/{$dm}/participants/{$ashaId}/role", ['role' => 'admin']);
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$dm}/participants/{$raviId}/role", ['role' => 'admin']);
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$dm}/title", ['title' => 'Not allowed']);
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$dm}/avatar", ['avatar_url' => mintedAvatarUrl('x')]);

    $conversation = DB::table('conversations')->where('id', $dm)->first();

    // A DM carries no title and no avatar -- conversations_dm_has_no_title is the backstop,
    // and no route may even try.
    expect($conversation->title)->toBeNull()
        ->and($conversation->avatar_url)->toBeNull()
        ->and(DB::table('participants')->where('conversation_id', $dm)->where('role', 'admin')->count())->toBe(0)
        ->and(DB::table('participants')->where('conversation_id', $dm)->whereNotNull('left_at')->count())->toBe(0);
});

it('refuses a group route on a saved-messages conversation the same way', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    $saved = (int) DB::table('conversations')
        ->where('dm_lo_user_id', $raviUser->id)->where('dm_hi_user_id', $raviUser->id)->value('id');

    // Saved Messages is a `dm` with lo = hi = self and exactly one participant. It is a group
    // route's most tempting target and gets the same answer.
    $onSaved = test()->withToken($ravi)->deleteJson("/api/v1/conversations/{$saved}/participants/me");
    $onNothing = test()->withToken($ravi)->deleteJson('/api/v1/conversations/999999/participants/me');

    $onSaved->assertStatus(404);

    expect($onSaved->getContent())->toBe($onNothing->getContent())
        ->and(DB::table('participants')->where('conversation_id', $saved)->whereNotNull('left_at')->count())->toBe(0);
});
