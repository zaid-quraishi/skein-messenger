<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;

// conversationIn() lives in tests/Pest.php.

it('finds or creates a direct conversation idempotently and always answers 200', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $first = $this->withToken($ravi)->postJson('/api/v1/conversations', [
        'type' => 'dm', 'peer_user_id' => $ashaUser->id,
    ])->assertStatus(200);

    $second = $this->withToken($ravi)->postJson('/api/v1/conversations', [
        'type' => 'dm', 'peer_user_id' => $ashaUser->id,
    ])->assertStatus(200);

    expect($first->json('conversation.id'))->toBe($second->json('conversation.id'));

    $conversation = $first->json('conversation');

    expect($conversation['type'])->toBe('dm')
        ->and($conversation['last_seq'])->toBe(0)
        ->and($conversation['last_rev'])->toBe(0)
        ->and($conversation['unread_count'])->toBe(0)
        ->and($conversation['pinned'])->toBeFalse()
        ->and($conversation['muted_until'])->toBeNull()
        ->and($conversation['last_message_at'])->not->toBeNull()
        ->and($conversation['participants'])->toHaveCount(2);

    // The user profiles ride along, so a chat-list row renders with no second call.
    expect(array_column($first->json('users'), 'id'))
        ->toBe([min((int) $raviUser->id, (int) $ashaUser->id), max((int) $raviUser->id, (int) $ashaUser->id)]);

    // Ordered pair, whichever direction it was created from.
    $row = DB::table('conversations')->find($conversation['id']);
    expect($row->dm_lo_user_id)->toBeLessThanOrEqual($row->dm_hi_user_id);
});

it('resolves a self-addressed conversation to saved messages', function () {
    ['token' => $token, 'user' => $user] = signIn('ravi@example.com', 'ravi_k');

    $saved = DB::table('conversations')
        ->where('dm_lo_user_id', $user->id)->where('dm_hi_user_id', $user->id)->first();

    $this->withToken($token)->postJson('/api/v1/conversations', ['peer_user_id' => $user->id])
        ->assertStatus(200)
        ->assertJsonPath('conversation.id', (int) $saved->id)
        ->assertJsonCount(1, 'conversation.participants');
});

it('rejects a group conversation', function () {
    ['token' => $token] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');

    $this->withToken($token)->postJson('/api/v1/conversations', [
        'type' => 'group', 'peer_user_id' => $asha->id,
    ])->assertStatus(422)->assertJsonPath('error.code', 'validation_failed');
});

it('refuses a provisional peer indistinguishably from a nonexistent one', function () {
    ['token' => $token] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $provisional] = signIn('new@example.com', username: null);

    $onProvisional = $this->withToken($token)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $provisional->id]);
    $onNothing = $this->withToken($token)
        ->postJson('/api/v1/conversations', ['peer_user_id' => 999999]);

    $onProvisional->assertStatus(404)->assertJsonPath('error.code', 'not_found');
    expect($onProvisional->getContent())->toBe($onNothing->getContent());
});

it('fails identically for a conversation the requester does not participate in', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['user' => $bo] = signIn('bo@example.com', 'bo_carter');

    $foreign = (int) $this->withToken($asha)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $bo->id])
        ->json('conversation.id');

    foreach ([['pinned', ['pinned' => true]], ['muted', ['muted_until' => null]]] as [$path, $body]) {
        $onForeign = $this->withToken($ravi)->putJson("/api/v1/conversations/{$foreign}/{$path}", $body);
        $onNothing = $this->withToken($ravi)->putJson("/api/v1/conversations/999999/{$path}", $body);

        $onForeign->assertStatus(404)->assertJsonPath('error.code', 'not_found');
        expect($onForeign->getContent())->toBe($onNothing->getContent());
    }

    // And no participant row was created as a side effect.
    expect(DB::table('participants')->where('conversation_id', $foreign)->count())->toBe(2)
        ->and($ashaUser->id)->toBeGreaterThan(0);
});

it('pins and unpins idempotently and privately', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) $this->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $ashaUser->id])
        ->json('conversation.id');

    $this->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/pinned", ['pinned' => true])->assertNoContent();
    $this->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/pinned", ['pinned' => true])->assertNoContent();

    expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $raviUser->id)->value('pinned'))->toBeTrue()
        ->and(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->value('pinned'))->toBeFalse();

    // The peer's view is untouched.
    $peerView = $this->withToken($asha)->getJson('/api/v1/conversations')->assertOk()->json();
    expect(conversationIn($peerView, $cid)['pinned'])->toBeFalse();

    $this->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/pinned", ['pinned' => false])->assertNoContent();
    $this->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/pinned", ['pinned' => false])->assertNoContent();

    expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $raviUser->id)->value('pinned'))->toBeFalse();
});

it('mutes with a timestamp, unmutes with null, and lets an elapsed mute lapse with no sweep', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) $this->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $ashaUser->id])
        ->json('conversation.id');

    $until = now()->addHours(8);

    $this->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/muted", ['muted_until' => $until->toIso8601String()])
        ->assertNoContent();

    expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $raviUser->id)->value('muted_until'))
        ->not->toBeNull();

    // An elapsed mute behaves as unmuted with nothing having run.
    DB::table('participants')->where('conversation_id', $cid)->where('user_id', $raviUser->id)
        ->update(['muted_until' => now()->subMinute()]);

    $view = $this->withToken($ravi)->getJson('/api/v1/conversations')->assertOk()->json();
    expect(conversationIn($view, $cid)['muted_until'])->not->toBeNull();

    $this->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/muted", ['muted_until' => null])->assertNoContent();
    $this->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/muted", ['muted_until' => null])->assertNoContent();

    expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $raviUser->id)->value('muted_until'))
        ->toBeNull();
});
