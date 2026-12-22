<?php

declare(strict_types=1);

use App\Models\User;
use Illuminate\Database\UniqueConstraintViolationException;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

it('returns the original group when an identical request is resubmitted', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    $members = User::factory()->count(3)->create();
    $key = (string) Str::uuid();

    $first = createGroup($ravi, $members->pluck('username')->all(), 'Sunday football', $key)
        ->assertStatus(201);

    $cid = (int) $first->json('conversation.id');
    $before = groupState($cid);
    $createdAt = DB::table('conversations')->where('id', $cid)->value('created_at');

    // Same status as the original: a different code would tell the caller which of its two
    // attempts committed, which is the fact the key makes irrelevant.
    $second = createGroup($ravi, $members->pluck('username')->all(), 'Sunday football', $key)
        ->assertStatus(201);

    expect((int) $second->json('conversation.id'))->toBe($cid)
        ->and(DB::table('conversations')->where('created_by', $raviUser->id)->where('type', 'group')->count())->toBe(1)
        ->and(DB::table('conversations')->where('id', $cid)->value('created_at'))->toBe($createdAt)
        // No second group_created, no participant created or modified, and no counter moved.
        ->and(groupState($cid))->toBe($before)
        ->and(systemEvents($cid))->toHaveCount(1);
});

it('stays safe to retry after the group has changed and the creator has left', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    $key = (string) Str::uuid();

    $cid = (int) createGroup($ravi, ['asha'], 'Sunday football', $key)->assertStatus(201)->json('conversation.id');

    // Promote Asha so the group keeps an admin, then rename it and leave.
    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}/role", ['role' => 'admin'])
        ->assertNoContent();
    test()->withToken($asha)->putJson("/api/v1/conversations/{$cid}/title", ['title' => 'Renamed'])->assertNoContent();
    test()->withToken($ravi)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    $before = groupState($cid);

    $retry = createGroup($ravi, ['asha'], 'Sunday football', $key)->assertStatus(201);

    expect($retry->json('conversation'))->toBeNull()
        ->and($retry->json('users'))->toBe([])
        ->and(groupState($cid))->toBe($before)
        ->and(DB::table('conversations')->where('type', 'group')->count())->toBe(1);
});

it('produces exactly one conversation when two devices of one creator submit the same key', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    $key = (string) Str::uuid();

    // A feature test shares one connection, so this is the sequential shape of the race rather
    // than the race itself. The property the race depends on is asserted directly below:
    // uniqueness is enforced by the index, so there is no window in which a prior existence
    // check could be defeated.
    $a = createGroup($ravi, [], 'Sunday football', $key)->assertStatus(201);
    $b = createGroup($ravi, [], 'Sunday football', $key)->assertStatus(201);

    expect((int) $a->json('conversation.id'))->toBe((int) $b->json('conversation.id'))
        ->and(DB::table('conversations')->where('created_by', $raviUser->id)->where('type', 'group')->count())->toBe(1);

    // The index -- not the action -- is what makes concurrent creations converge.
    expect(fn () => DB::statement(
        "INSERT INTO conversations (type, title, created_by, creation_key, last_message_at)
         VALUES ('group', 'Sunday football', ?, ?, now())",
        [$raviUser->id, $key],
    ))->toThrow(UniqueConstraintViolationException::class);
});

it('lets two different creators use the same key value', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');
    $key = 'shared-key';

    $one = (int) createGroup($ravi, [], 'Ravi group', $key)->assertStatus(201)->json('conversation.id');
    $two = (int) createGroup($asha, [], 'Asha group', $key)->assertStatus(201)->json('conversation.id');

    expect($one)->not->toBe($two)
        ->and(DB::table('conversations')->where('type', 'group')->count())->toBe(2);
});

it('rejects a creation carrying no key, an empty key or a malformed one', function (mixed $key) {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    test()->withToken($ravi)->postJson('/api/v1/conversations/groups', [
        'title' => 'Sunday football',
        'usernames' => [],
        'creation_key' => $key,
    ])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');

    expect(DB::table('conversations')->where('type', 'group')->count())->toBe(0);
})->with([
    'missing' => [null],
    'empty' => [''],
    'blank' => ['   '],
    'too long' => [str_repeat('k', 65)],
    'not a string' => [['a']],
]);

it('lets two groups with identical membership coexist under different keys', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    $members = User::factory()->count(3)->create()->pluck('username')->all();

    $one = (int) createGroup($ravi, $members, 'Sunday football')->assertStatus(201)->json('conversation.id');
    $two = (int) createGroup($ravi, $members, 'Sunday football')->assertStatus(201)->json('conversation.id');

    expect($one)->not->toBe($two);

    // No uniqueness rule scoped to a set of users applies to type='group'; each group holds
    // its own four participants and neither altered the other.
    foreach ([$one, $two] as $cid) {
        expect(DB::table('participants')->where('conversation_id', $cid)->count())->toBe(4)
            ->and((int) DB::table('conversations')->where('id', $cid)->value('last_seq'))->toBe(1);
    }
});
