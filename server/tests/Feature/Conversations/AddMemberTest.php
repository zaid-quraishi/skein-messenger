<?php

declare(strict_types=1);

use App\Models\User;
use Illuminate\Support\Facades\DB;

it('lets a participant holding role member add someone', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    $newcomer = User::factory()->create();

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->value('role'))
        ->toBe('member');

    $response = test()->withToken($asha)
        ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => $newcomer->username])
        ->assertOk();

    expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $newcomer->id)->value('role'))
        ->toBe('member')
        ->and(systemEvents($cid))->toBe([
            ['seq' => 1, 'k' => 'group_created', 'a' => (int) DB::table('conversations')->where('id', $cid)->value('created_by'), 'v' => 'Sunday football'],
            ['seq' => 2, 'k' => 'member_added', 'a' => (int) $ashaUser->id, 't' => [(int) $newcomer->id]],
        ]);

    // The caller gets the new roster back, so the member list renders without a second request
    // that would race the change it just made.
    expect(array_column($response->json('users'), 'id'))
        ->toContain((int) $newcomer->id)
        ->and($response->json('conversation.last_seq'))->toBe(2);
});

it('fails a non-participant add identically to an add against no conversation', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $outsider] = signIn('bo@example.com', 'bo_carter');
    $newcomer = User::factory()->create();

    $cid = (int) createGroup($ravi, [])->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    $onForeign = test()->withToken($outsider)
        ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => $newcomer->username]);
    $onNothing = test()->withToken($outsider)
        ->postJson('/api/v1/conversations/999999/participants', ['username' => $newcomer->username]);

    $onForeign->assertStatus(404)->assertJsonPath('error.code', 'not_found');

    expect($onForeign->getContent())->toBe($onNothing->getContent())
        ->and(groupState($cid))->toBe($before)
        ->and(DB::table('participants')->where('user_id', $newcomer->id)->count())->toBe(0);
});

it('succeeds changing nothing when the target is already a current participant', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    test()->withToken($ravi)
        ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => 'asha'])
        ->assertOk();

    // Role, joined_at, last_seq, last_rev, updated_at and the message count are all in the
    // snapshot, so "no participant record is created or modified" and "no seq is consumed" are
    // one assertion.
    expect(groupState($cid))->toBe($before)
        ->and(systemEvents($cid))->toHaveCount(1)
        ->and($ashaUser->id)->toBeGreaterThan(0);
});

it('collapses two adds of the same user to one membership with neither failing', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');
    $newcomer = User::factory()->create();

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    // Sequential here -- a feature test shares one connection. The convergence is structural
    // rather than timing-dependent: the second add's ON CONFLICT arbiter is the composite
    // primary key, and its `left_at IS NOT NULL` guard is what makes the loser a no-op instead
    // of a collision. The genuinely interleaved version lives in tests/Concurrency.
    foreach ([$ravi, $asha] as $token) {
        test()->withToken($token)
            ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => $newcomer->username])
            ->assertOk();
    }

    expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $newcomer->id)->count())->toBe(1)
        ->and(collect(systemEvents($cid))->where('k', 'member_added'))->toHaveCount(1)
        ->and((int) DB::table('conversations')->where('id', $cid)->value('last_seq'))->toBe(2);
});

it('resolves the added username case-insensitively and refuses one matching nobody', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, [])->assertStatus(201)->json('conversation.id');

    test()->withToken($ravi)
        ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => 'AsHa'])
        ->assertOk();

    expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->exists())
        ->toBeTrue();

    $before = groupState($cid);

    test()->withToken($ravi)
        ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => 'nobody_here'])
        ->assertStatus(422)
        ->assertJsonPath('error.fields.username', ['unknown']);

    expect(groupState($cid))->toBe($before);
});

it('serves the whole history to a member added after it was written', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, [])->assertStatus(201)->json('conversation.id');

    foreach (range(1, 5) as $i) {
        send($ravi, $cid, "before you arrived {$i}")->assertSuccessful();
    }

    test()->withToken($ravi)
        ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => 'asha'])
        ->assertOk();

    // No history copy, no back-fill and no per-member visibility window: the conversation
    // simply appears in the delta and sync serves it from rev 0.
    $delta = test()->withToken($asha)->getJson('/api/v1/conversations')->assertOk()->json();
    expect(conversationIn($delta, $cid))->not->toBeNull();

    $payload = test()->withToken($asha)->postJson('/api/v1/sync', [
        'v' => 1,
        't' => 'sync.request',
        'd' => ['cursors' => [['cid' => (string) $cid, 'rev' => 0]]],
    ])->assertOk()->json();

    $seqs = collect($payload['d']['batches'][0]['messages'])->pluck('seq')->all();

    expect($seqs)->toBe([1, 2, 3, 4, 5, 6, 7])
        ->and($ashaUser->id)->toBeGreaterThan(0);
});
