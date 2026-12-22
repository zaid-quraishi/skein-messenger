<?php

declare(strict_types=1);

use App\Actions\Conversations\SetGroupAvatar;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;

it('lets an admin set and then clear the avatar, minting one event each time', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $since = urlencode(now()->subMinute()->toIso8601String());
    $url = mintedAvatarUrl('groups/91');

    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/avatar", ['avatar_url' => $url])
        ->assertNoContent();

    expect(DB::table('conversations')->where('id', $cid)->value('avatar_url'))->toBe($url)
        ->and(systemEvents($cid)[1])
        ->toBe(['seq' => 2, 'k' => SystemEvent::AVATAR_CHANGED, 'a' => (int) $raviUser->id]);

    $delta = test()->withToken($asha)->getJson("/api/v1/conversations?since={$since}")->assertOk()->json();
    expect(conversationIn($delta, $cid)['avatar_url'])->toBe($url);

    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/avatar", ['avatar_url' => null])
        ->assertNoContent();

    expect(DB::table('conversations')->where('id', $cid)->value('avatar_url'))->toBeNull()
        ->and(collect(systemEvents($cid))->where('k', SystemEvent::AVATAR_CHANGED))->toHaveCount(2);
});

it('refuses an avatar change by a member and by a non-participant, differently', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');
    ['token' => $outsider] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    test()->withToken($asha)->putJson("/api/v1/conversations/{$cid}/avatar", ['avatar_url' => mintedAvatarUrl('x')])
        ->assertStatus(422)
        ->assertJsonPath('error.fields.role', ['admin_required']);

    test()->withToken($outsider)->putJson("/api/v1/conversations/{$cid}/avatar", ['avatar_url' => mintedAvatarUrl('x')])
        ->assertStatus(404);

    expect(groupState($cid))->toBe($before);
});

it('rejects an unusable reference with the stored value unchanged', function (string $url) {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $cid = (int) createGroup($ravi, [], 'Sunday football', null, mintedAvatarUrl('keep'))
        ->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/avatar", ['avatar_url' => $url])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');

    expect(groupState($cid))->toBe($before)
        ->and(DB::table('conversations')->where('id', $cid)->value('avatar_url'))
        ->toBe(mintedAvatarUrl('keep'));
})->with([
    'relative path' => ['/groups/91.png'],
    'scheme relative' => ['//cdn.example.com/91.png'],
    'bare host' => ['cdn.example.com/91.png'],
    'javascript scheme' => ['javascript:alert(1)'],
    'no host' => ['https://'],
    'foreign host' => ['https://attacker.example/a.png'],
    'own host, other path' => [fn () => rtrim((string) config('app.url'), '/').'/evil.png'],
    'own avatar route, bad key' => [fn () => rtrim((string) config('app.url'), '/').'/api/v1/avatars/zz/not-a-key'],
    'minted path on a foreign host' => [fn () => str_replace((string) parse_url((string) config('app.url'), PHP_URL_HOST), 'attacker.example', mintedAvatarUrl('x'))],
    'minted reference with a suffix' => [fn () => mintedAvatarUrl('x').'?x=https://attacker.example'],
]);

it('refuses to create a group whose avatar is on a foreign host', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    signIn('asha@example.com', 'asha');

    createGroup($ravi, ['asha'], 'hi', null, 'https://attacker.example/a.png')
        ->assertStatus(422)
        ->assertJsonPath('error.fields.avatar_url', ['invalid']);

    expect(DB::table('conversations')->where('type', 'group')->count())->toBe(0);

    createGroup($ravi, ['asha'], 'hi', null, mintedAvatarUrl('ok'))->assertStatus(201);
});

it('rejects a reference one character over the ceiling', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    $cid = (int) createGroup($ravi, [])->assertStatus(201)->json('conversation.id');

    $prefix = mintedAvatarUrl('x').'?';
    $url = $prefix.str_repeat('a', SetGroupAvatar::MAX_LENGTH + 1 - strlen($prefix));

    expect(strlen($url))->toBe(SetGroupAvatar::MAX_LENGTH + 1);

    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/avatar", ['avatar_url' => $url])
        ->assertStatus(422)
        ->assertJsonPath('error.fields.avatar_url', ['too_long']);

    // A minted reference is fixed-length and far below the ceiling, so the ceiling now only
    // bounds what a client can make the validator read.
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/avatar", ['avatar_url' => mintedAvatarUrl('x')])
        ->assertNoContent();
});

it('mints nothing when the avatar is set to the value it already holds', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    $url = mintedAvatarUrl('groups/91');

    $cid = (int) createGroup($ravi, [], 'Sunday football', null, $url)->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/avatar", ['avatar_url' => $url])
        ->assertNoContent();

    expect(groupState($cid))->toBe($before)
        ->and(systemEvents($cid))->toHaveCount(1);

    // Null to null is the same no-op, which is why step 1 uses IS DISTINCT FROM rather than
    // `<>`: two nulls are equal under it.
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/avatar", ['avatar_url' => null])->assertNoContent();

    $cleared = groupState($cid);

    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/avatar", ['avatar_url' => null])->assertNoContent();

    expect(groupState($cid))->toBe($cleared);
});
