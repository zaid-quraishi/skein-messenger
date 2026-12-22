<?php

declare(strict_types=1);

use App\Exceptions\ApiException;
use App\Support\GroupTitle;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;

it('lets an admin change the title and carries it to every member', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $since = urlencode(now()->subMinute()->toIso8601String());

    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/title", ['title' => 'Sunday football ⚽'])
        ->assertNoContent();

    expect(DB::table('conversations')->where('id', $cid)->value('title'))->toBe('Sunday football ⚽')
        ->and(systemEvents($cid)[1])->toBe([
            'seq' => 2,
            'k' => SystemEvent::TITLE_CHANGED,
            'a' => (int) $raviUser->id,
            'v' => 'Sunday football ⚽',
        ]);

    $delta = test()->withToken($asha)->getJson("/api/v1/conversations?since={$since}")->assertOk()->json();

    expect(conversationIn($delta, $cid)['title'])->toBe('Sunday football ⚽');
});

it('refuses a title change by a member, distinguishably from a non-participant', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');
    ['token' => $outsider] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    test()->withToken($asha)->putJson("/api/v1/conversations/{$cid}/title", ['title' => 'Hijacked'])
        ->assertStatus(422)
        ->assertJsonPath('error.fields.role', ['admin_required']);

    test()->withToken($outsider)->putJson("/api/v1/conversations/{$cid}/title", ['title' => 'Hijacked'])
        ->assertStatus(404)
        ->assertJsonPath('error.code', 'not_found');

    expect(groupState($cid))->toBe($before);
});

it('refuses a member setting the title to the value it already holds', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'], 'Sunday football')->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    // The no-change predicate lives in step 1, so this path reaches the same classifier as any
    // other zero-row write -- and entitlement is decided before "nothing to do" is.
    test()->withToken($asha)->putJson("/api/v1/conversations/{$cid}/title", ['title' => 'Sunday football'])
        ->assertStatus(422)
        ->assertJsonPath('error.fields.role', ['admin_required']);

    expect(groupState($cid))->toBe($before);
});

it('accepts exactly 120 code points after normalisation, including a combining form', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    $cid = (int) createGroup($ravi, [])->assertStatus(201)->json('conversation.id');

    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/title", ['title' => str_repeat('a', 120)])
        ->assertNoContent();

    expect(DB::table('conversations')->where('id', $cid)->value('title'))->toBe(str_repeat('a', 120));

    // 240 code points decomposed, 120 after NFC. Normalising before the length check is what
    // makes two clients that compose differently hit one ceiling.
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/title", ['title' => str_repeat("e\u{0301}", 120)])
        ->assertNoContent();

    expect(mb_strlen((string) DB::table('conversations')->where('id', $cid)->value('title'), 'UTF-8'))->toBe(120);
});

it('rejects a contentless title with nothing stored', function (mixed $title) {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    $cid = (int) createGroup($ravi, [], 'Sunday football')->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/title", ['title' => $title])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.title', ['required']);

    expect(groupState($cid))->toBe($before);
})->with([
    'empty' => [''],
    'whitespace only' => ["  \t "],
    'zero width only' => ["\u{200B}\u{2060}"],
    'omitted' => [null],
    'not a string' => [42],
]);

it('rejects a contentless title at the normaliser, whatever reaches it', function (mixed $title, string $rule) {
    expect(fn () => GroupTitle::normalise($title))
        ->toThrow(fn (ApiException $e) => expect($e->fields)->toBe(['title' => [$rule]]));
})->with([
    'empty' => ['', 'empty'],
    'whitespace only' => ["  \t ", 'empty'],
    'zero width only' => ["\u{200B}\u{2060}", 'empty'],
    'null' => [null, 'required'],
    'not a string' => [42, 'required'],
    'over length' => [str_repeat('a', 121), 'too_long'],
]);

it('rejects 121 code points without truncating', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    $cid = (int) createGroup($ravi, [], 'Sunday football')->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/title", ['title' => str_repeat('a', 121)])
        ->assertStatus(422)
        ->assertJsonPath('error.fields.title', ['too_long']);

    expect(groupState($cid))->toBe($before)
        ->and(DB::table('conversations')->where('id', $cid)->value('title'))->toBe('Sunday football');
});

it('mints nothing when an admin sets the title to its current value', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    $cid = (int) createGroup($ravi, [], 'Sunday football')->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/title", ['title' => 'Sunday football'])
        ->assertNoContent();

    // A whitespace variant normalises to the same stored value, so it is the same no-op rather
    // than a second event for an identical title.
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/title", ['title' => '  Sunday football  '])
        ->assertNoContent();

    expect(groupState($cid))->toBe($before)
        ->and(systemEvents($cid))->toHaveCount(1);
});
