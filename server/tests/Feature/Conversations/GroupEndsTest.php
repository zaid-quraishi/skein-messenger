<?php

declare(strict_types=1);

use App\Models\User;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

it('ends the group when the sole remaining participant leaves, retaining everything', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    send($ravi, $cid, 'one for the record')->assertSuccessful();

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();
    test()->withToken($ravi)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    $conversation = DB::table('conversations')->where('id', $cid)->first();

    expect(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->count())->toBe(0)
        // Nothing is hard-deleted: not the conversation, not its counters, not a message row,
        // not a participant record carrying its marker.
        ->and($conversation)->not->toBeNull()
        ->and(DB::table('participants')->where('conversation_id', $cid)->count())->toBe(2)
        ->and(DB::table('messages')->where('conversation_id', $cid)->count())->toBe(4)
        ->and((int) $conversation->last_seq)->toBe(4)
        // No promotion: there is nobody left to promote, and no role was written on the way
        // out.
        ->and(DB::table('participants')->where('conversation_id', $cid)->where('role', 'admin')->count())->toBe(1)
        ->and(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $raviUser->id)->value('role'))
        ->toBe('admin');

    // The final departure holds its own seq, minted like any other even though no recipient
    // remains for a fan-out or a push to act on.
    $events = systemEvents($cid);

    expect(end($events))->toBe(['seq' => 4, 'k' => 'member_left', 'a' => (int) $raviUser->id])
        ->and(collect($events)->where('k', 'member_promoted'))->toHaveCount(0);
});

it('accepts no send to an ended group, from a former participant or anyone else', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $outsider] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, [])->assertStatus(201)->json('conversation.id');
    test()->withToken($ravi)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    $lastSeq = (int) DB::table('conversations')->where('id', $cid)->value('last_seq');

    $onEnded = send($ravi, $cid, 'anybody there', (string) Str::uuid());
    $onNothing = send($ravi, 999999, 'anybody there', (string) Str::uuid());

    $onEnded->assertStatus(404)->assertJsonPath('error.code', 'not_found');

    expect($onEnded->getContent())->toBe($onNothing->getContent());

    send($outsider, $cid, 'hello?', (string) Str::uuid())->assertStatus(404);

    expect((int) DB::table('conversations')->where('id', $cid)->value('last_seq'))->toBe($lastSeq)
        ->and(DB::table('messages')->where('conversation_id', $cid)->where('type', 'text')->count())->toBe(0);
});

it('cannot be revived by an add or a rejoin', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');
    $stranger = User::factory()->create();

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();
    test()->withToken($ravi)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    $before = groupState($cid);

    // Every operation requires a current participant to authorise it and none remains, so
    // there is no route back in -- not for a former member and not for the creator.
    $onEnded = test()->withToken($ravi)
        ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => $stranger->username]);
    $onNothing = test()->withToken($ravi)
        ->postJson('/api/v1/conversations/999999/participants', ['username' => $stranger->username]);

    $onEnded->assertStatus(404);
    expect($onEnded->getContent())->toBe($onNothing->getContent());

    test()->withToken($asha)
        ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => 'asha'])
        ->assertStatus(404);

    expect(groupState($cid))->toBe($before)
        ->and(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->count())->toBe(0);
});

it('is unreadable by everyone once it has ended', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $cid = (int) createGroup($ravi, [])->assertStatus(201)->json('conversation.id');
    test()->withToken($ravi)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    // Readership follows current participation, so the conversation simply is not theirs any
    // more -- no new predicate anywhere made that true.
    $delta = test()->withToken($ravi)->getJson('/api/v1/conversations')->assertOk()->json();

    expect(conversationIn($delta, $cid))->toBeNull();

    // And every watermark route refuses it exactly as a nonexistent id does.
    $onEnded = test()->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/read", ['seq' => 1]);
    $onNothing = test()->withToken($ravi)->postJson('/api/v1/conversations/999999/read', ['seq' => 1]);

    $onEnded->assertStatus(404);
    expect($onEnded->getContent())->toBe($onNothing->getContent());
});
