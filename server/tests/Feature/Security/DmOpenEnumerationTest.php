<?php

declare(strict_types=1);

use App\Models\User;
use App\Support\StrangerBudget;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

it('answers 404 and creates nothing when either side has blocked the other', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['token' => $bo, 'user' => $boUser] = signIn('bo@example.com', 'bo_carter');

    presenceBlock($asha, (int) $raviUser->id);   // asha blocked ravi
    presenceBlock($ravi, (int) $boUser->id);     // ravi blocked bo

    test()->withToken($ravi)->postJson('/api/v1/conversations', ['peer_user_id' => $ashaUser->id])
        ->assertStatus(404);
    test()->withToken($bo)->postJson('/api/v1/conversations', ['peer_user_id' => $raviUser->id])
        ->assertStatus(404);

    expect(DB::table('conversations')->where('type', 'dm')->whereColumn('dm_lo_user_id', '<>', 'dm_hi_user_id')->count())->toBe(0);
});

it('caps new direct conversations per hour, counting unknown ids too', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');

    $budget = StrangerBudget::PER_HOUR;

    for ($i = 0; $i < $budget; $i++) {
        // Ids that exist nowhere: each is a 404, and each still costs one.
        test()->withToken($ravi)->postJson('/api/v1/conversations', ['peer_user_id' => 900000 + $i])
            ->assertStatus(404);
    }

    test()->withToken($ravi)->postJson('/api/v1/conversations', ['peer_user_id' => $asha->id])
        ->assertStatus(429);

    expect(DB::table('conversations')->where('type', 'dm')->whereColumn('dm_lo_user_id', '<>', 'dm_hi_user_id')->count())->toBe(0);
});

it('never charges re-opening a conversation that already exists', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');

    test()->withToken($ravi)->postJson('/api/v1/conversations', ['peer_user_id' => $asha->id])->assertOk();

    for ($i = 0; $i < StrangerBudget::PER_HOUR + 5; $i++) {
        test()->withToken($ravi)->postJson('/api/v1/conversations', ['peer_user_id' => $asha->id])->assertOk();
    }
});

/*
 * The same hole through a second door: `PUT /blocks/{id}` accepts any id and `GET /blocks`
 * answers the profile of everyone on the list, so blocking id 1..max and reading the list once
 * was the whole user table. Both routes spend one budget.
 */
it('caps blocking strangers by id on the same budget, so GET /blocks cannot list every user', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');

    for ($i = 0; $i < StrangerBudget::PER_HOUR; $i++) {
        // An unknown id is still the silent 204 it always was, and still costs one.
        test()->withToken($ravi)->putJson('/api/v1/blocks/'.(900000 + $i))->assertNoContent();
    }

    test()->withToken($ravi)->putJson("/api/v1/blocks/{$asha->id}")->assertStatus(429);
    test()->withToken($ravi)->postJson('/api/v1/conversations', ['peer_user_id' => $asha->id])->assertStatus(429);

    test()->withToken($ravi)->getJson('/api/v1/blocks')->assertOk()->assertJsonPath('users', []);
});

it('never charges blocking somebody you share a conversation with, or a repeat of a block', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');
    test()->withToken($ravi)->postJson('/api/v1/conversations', ['peer_user_id' => $asha->id])->assertOk();

    for ($i = 1; $i < StrangerBudget::PER_HOUR; $i++) {
        test()->withToken($ravi)->putJson('/api/v1/blocks/'.(900000 + $i))->assertNoContent();
    }

    // The budget is now spent. Blocking the person in the chat still works, and so does its
    // retry.
    test()->withToken($ravi)->putJson("/api/v1/blocks/{$asha->id}")->assertNoContent();
    test()->withToken($ravi)->putJson("/api/v1/blocks/{$asha->id}")->assertNoContent();
    test()->withToken($ravi)->putJson('/api/v1/blocks/999999')->assertStatus(429);
});

/** A contact card for a bare user id, sent into `$cid`. */
function sendCard(string $token, int $cid, int $userId)
{
    return test()->withToken($token)->postJson("/api/v1/conversations/{$cid}/messages", [
        'client_id' => (string) Str::uuid(), 'type' => 'contact', 'contact' => ['user_id' => $userId],
    ]);
}

/*
| And a third: a contact card takes a bare id and is served back with that person's name,
| handle and picture. Forty-five cards to your own Saved Messages were forty-five profiles.
*/
it('caps contact cards for strangers on the same budget, unknown ids included', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');
    $saved = (int) test()->withToken($ravi)->postJson('/api/v1/conversations', ['peer_user_id' => $raviUser->id])
        ->assertOk()->json('conversation.id');

    for ($i = 0; $i < StrangerBudget::PER_HOUR; $i++) {
        sendCard($ravi, $saved, 900000 + $i)->assertStatus(422);
    }

    sendCard($ravi, $saved, (int) $asha->id)->assertStatus(429);

    expect(DB::table('message_contacts')->count())->toBe(0);
});

it('never charges the card of somebody you share a conversation with, or your own', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');
    $cid = (int) test()->withToken($ravi)->postJson('/api/v1/conversations', ['peer_user_id' => $asha->id])
        ->assertOk()->json('conversation.id');

    for ($i = 0; $i < StrangerBudget::PER_HOUR + 2; $i++) {
        sendCard($ravi, $cid, (int) $asha->id)->assertSuccessful();
        sendCard($ravi, $cid, (int) $raviUser->id)->assertSuccessful();
    }
});

it('answers a card for a blocked or unfinished account exactly like an unknown id', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['user' => $boUser] = signIn('bo@example.com', 'bo_carter');
    $unfinished = User::factory()->provisional()->create();
    $saved = (int) test()->withToken($ravi)->postJson('/api/v1/conversations', ['peer_user_id' => $raviUser->id])
        ->assertOk()->json('conversation.id');

    presenceBlock($asha, (int) $raviUser->id);
    presenceBlock($ravi, (int) $boUser->id);

    $unknown = sendCard($ravi, $saved, 999999)->assertStatus(422)->json();

    foreach ([$ashaUser->id, $boUser->id, $unfinished->id] as $id) {
        expect(sendCard($ravi, $saved, (int) $id)->assertStatus(422)->json())->toBe($unknown);
    }
});
