<?php

declare(strict_types=1);

use App\Models\User;
use App\Support\Preview;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

it('creates a group with four members, one admin and one creation event', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    $members = User::factory()->count(4)->create();

    $response = createGroup($ravi, $members->pluck('username')->all(), 'Sunday football')
        ->assertStatus(201);

    $cid = (int) $response->json('conversation.id');

    // Five participant records: the creator and each named member.
    $rows = DB::table('participants')->where('conversation_id', $cid)->orderBy('user_id')->get();

    expect($rows)->toHaveCount(5)
        ->and($rows->firstWhere('user_id', $raviUser->id)->role)->toBe('admin')
        ->and($rows->where('role', 'admin')->count())->toBe(1)
        ->and($rows->where('role', 'member')->count())->toBe(4)
        ->and((int) DB::table('conversations')->where('id', $cid)->value('created_by'))->toBe((int) $raviUser->id);

    // Enough to render a chat-list row AND a header with no further request.
    $conversation = $response->json('conversation');

    expect($conversation['type'])->toBe('group')
        ->and($conversation['title'])->toBe('Sunday football')
        ->and($conversation['avatar_url'])->toBeNull()
        ->and($conversation['last_seq'])->toBe(1)
        ->and($conversation['last_rev'])->toBe(1)
        ->and($conversation['last_message_at'])->not->toBeNull()
        ->and($conversation['last_message_sender_id'])->toBeNull()
        ->and($conversation['unread_count'])->toBe(0)
        ->and($conversation['pinned'])->toBeFalse()
        ->and($conversation['muted_until'])->toBeNull();

    // Every profile the group names rides along, so the member list is not a column of unnamed
    // rows on first render.
    expect(array_column($response->json('users'), 'id'))
        ->toBe($rows->pluck('user_id')->map(fn ($id) => (int) $id)->all());

    // A group carries no DM pair: conversations_dm_has_pair binds both ways, so a group can
    // never collide on conversations_dm_pair_unique.
    $row = DB::table('conversations')->where('id', $cid)->first();
    expect($row->dm_lo_user_id)->toBeNull()->and($row->dm_hi_user_id)->toBeNull();
});

it('mints exactly one group_created at seq 1 for forty initial members', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    // Factories, not signIn(): forty sign-ins would trip the auth-verify limiter and fail this
    // test for a reason that has nothing to do with groups.
    $names = User::factory()->count(40)->create()->pluck('username');

    $cid = (int) createGroup($ravi, $names->all())->assertStatus(201)->json('conversation.id');

    $messages = DB::table('messages')->where('conversation_id', $cid)->get();

    expect($messages)->toHaveCount(1)
        ->and($messages[0]->type)->toBe('system')
        ->and((int) $messages[0]->seq)->toBe(1)
        ->and($messages[0]->sender_id)->toBeNull()
        ->and($messages[0]->client_id)->toBeNull()
        ->and((int) DB::table('conversations')->where('id', $cid)->value('last_seq'))->toBe(1)
        ->and(DB::table('conversations')->where('id', $cid)->value('last_message_preview'))
        ->toBe(Preview::systemMarker(SystemEvent::GROUP_CREATED))
        ->and(DB::table('participants')->where('conversation_id', $cid)->count())->toBe(41);

    expect(systemEvents($cid))->toBe([
        ['seq' => 1, 'k' => 'group_created', 'a' => (int) $raviUser->id, 'v' => 'Sunday football'],
    ]);
});

it('rejects a title that is missing, empty, blank or invisible and creates nothing', function (mixed $title) {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    test()->withToken($ravi)->postJson('/api/v1/conversations/groups', [
        'title' => $title,
        'usernames' => [],
        'creation_key' => (string) Str::uuid(),
    ])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');

    expect(DB::table('conversations')->where('type', 'group')->count())->toBe(0)
        ->and(DB::table('participants')->count())->toBe(1); // Saved Messages only.
})->with([
    'omitted' => [null],
    'empty' => [''],
    'whitespace only' => ["  \t  "],
    'zero width only' => ["\u{200B}\u{FEFF}"],
    'not a string' => [42],
]);

it('accepts exactly 120 code points after normalisation and rejects 121 without truncating', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $ok = str_repeat('a', 120);
    $cid = (int) createGroup($ravi, [], $ok)->assertStatus(201)->json('conversation.id');
    expect(DB::table('conversations')->where('id', $cid)->value('title'))->toBe($ok);

    // 120 code points expressed with combining marks: 240 code points decomposed, 120 after
    // NFC. Normalisation runs BEFORE the length check or this is 240.
    $combining = str_repeat("e\u{0301}", 120);
    expect(mb_strlen($combining, 'UTF-8'))->toBe(240);

    $decomposed = (int) createGroup($ravi, [], $combining)->assertStatus(201)->json('conversation.id');
    expect(mb_strlen((string) DB::table('conversations')->where('id', $decomposed)->value('title'), 'UTF-8'))->toBe(120);

    $before = DB::table('conversations')->where('type', 'group')->count();

    createGroup($ravi, [], str_repeat('a', 121))
        ->assertStatus(422)
        ->assertJsonPath('error.fields.title', ['too_long']);

    // Nothing stored, and above all nothing stored TRUNCATED to 120.
    expect(DB::table('conversations')->where('type', 'group')->count())->toBe($before)
        ->and(DB::table('conversations')->where('title', str_repeat('a', 120))->count())->toBe(1);
});

it('collapses a line break rather than preserving it', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $cid = (int) createGroup($ravi, [], "Sunday\nfootball")->assertStatus(201)->json('conversation.id');

    expect(DB::table('conversations')->where('id', $cid)->value('title'))->toBe('Sunday football');
});

it('creates nothing when one of three usernames resolves to nobody', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');
    ['user' => $priya] = signIn('priya@example.com', 'priya');

    $unknown = createGroup($ravi, ['asha', 'priya', 'nobody_here'])
        ->assertStatus(422)
        ->assertJsonPath('error.fields.usernames', ['unknown']);

    expect(DB::table('conversations')->where('type', 'group')->count())->toBe(0)
        ->and(DB::table('participants')->where('user_id', $asha->id)->count())->toBe(1)
        ->and(DB::table('participants')->where('user_id', $priya->id)->count())->toBe(1);

    // A provisional account has no username, so it is unreachable by the same path and by the
    // same rule -- and the two failures are byte-identical.
    signIn('new@example.com', username: null);

    $provisional = createGroup($ravi, ['asha', 'priya', 'new_person'])->assertStatus(422);

    expect($provisional->getContent())->toBe($unknown->getContent())
        ->and(DB::table('conversations')->where('type', 'group')->count())->toBe(0);
});

it('resolves a username differing only in letter case', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['AsHa'])->assertStatus(201)->json('conversation.id');

    expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $asha->id)->exists())->toBeTrue();
});

it('treats the creator naming themselves as one participant, not two', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['ravi_k', 'asha', 'ASHA'])->assertStatus(201)->json('conversation.id');

    expect(DB::table('participants')->where('conversation_id', $cid)->count())->toBe(2)
        ->and(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $asha->id)->value('role'))
        ->toBe('member');
});

it('creates a group at exactly the cap and refuses one above it', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    // 500 users, so 499 of them plus the creator is exactly the cap and all 500 of them plus
    // the creator is one over it.
    $names = collect(range(1, 500))->map(fn (int $i) => "cap_member_{$i}");

    DB::table('users')->insert($names->map(fn (string $name) => [
        'email' => "{$name}@example.com",
        'username' => $name,
        'display_name' => 'Cap Member',
        'created_at' => now(),
        'updated_at' => now(),
    ])->all());

    $cid = (int) createGroup($ravi, $names->take(499)->all())->assertStatus(201)->json('conversation.id');

    expect(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->count())->toBe(500);

    $groups = DB::table('conversations')->where('type', 'group')->count();
    $before = groupState($cid);

    createGroup($ravi, $names->all())
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        // The rule names the limit, so a client renders an accurate message without
        // hard-coding 500 in its own copy.
        ->assertJsonPath('error.fields.usernames', ['group_full']);

    expect(DB::table('conversations')->where('type', 'group')->count())->toBe($groups)
        ->and(groupState($cid))->toBe($before);
});
