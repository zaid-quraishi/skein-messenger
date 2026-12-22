<?php

declare(strict_types=1);

use App\Actions\Users\UploadAvatar;
use App\Support\SystemEvent;
use Illuminate\Http\UploadedFile;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Illuminate\Testing\TestResponse;
use Tests\Feature\Attachments\MediaFixtures as Fx;

/*
 * POST /conversations/{id}/avatar -- the group avatar BY UPLOAD
 *
 * `PUT` beside it takes a reference and is untouched; `GroupAvatarTest` covers that path.
 */

beforeEach(function (): void {
    Storage::fake('local');
    config(['skein.media.accel' => false]);
});

/** `POST /conversations/{id}/avatar` -- multipart, one `file` part. */
function postGroupAvatar(string $token, int $cid, ?UploadedFile $file): TestResponse
{
    return Fx::request()->withToken($token)
        ->post("/api/v1/conversations/{$cid}/avatar", $file === null ? [] : ['file' => $file]);
}

/** @return list<string> */
function groupAvatarFiles(): array
{
    return Fx::disk()->allFiles('avatars');
}

it('lets an admin upload an avatar, minting one event that reaches every participant', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $since = urlencode(now()->subMinute()->toIso8601String());

    $original = Fx::jpegWithExif(1600, 1200);
    expect(Fx::exifOf($original))->toHaveKey('GPSLatitude');

    postGroupAvatar($ravi, $cid, Fx::upload($original, 'team.jpg'))->assertNoContent();

    $stored = (string) DB::table('conversations')->where('id', $cid)->value('avatar_url');
    $edge = (int) config('skein.avatar.edge');

    // A reference of exactly the shape a user avatar produces, so a client renders both by one
    // path -- and one an absolute-URL validator accepts, which is what lets the upload path
    // reuse `SetGroupAvatar` rather than need a second one.
    expect($stored)->toStartWith('http://localhost/api/v1/avatars/')
        ->and(strlen($stored))->toBeLessThanOrEqual(2048);

    $bytes = (string) Fx::disk()->get(UploadAvatar::PATH.substr($stored, strlen('http://localhost/api/v1/avatars/')));

    // The user avatar's rule, applied by the user avatar's code: square, bounded, re-encoded,
    // and therefore stripped. Not a second rule written for groups.
    expect(array_slice(getimagesizefromstring($bytes), 0, 2))->toBe([$edge, $edge])
        ->and($bytes)->not->toBe($original)
        ->and(Fx::exifOf($bytes))->not->toHaveKey('GPSLatitude')
        ->and(Fx::exifOf($bytes))->not->toHaveKey('Model');

    // Exactly one `avatar_changed`, naming the acting admin and carrying no value --
    // byte-identical to what the reference path mints.
    expect(systemEvents($cid)[1])
        ->toBe(['seq' => 2, 'k' => SystemEvent::AVATAR_CHANGED, 'a' => (int) $raviUser->id])
        ->and(collect(systemEvents($cid))->where('k', SystemEvent::AVATAR_CHANGED))->toHaveCount(1);

    // And it reaches the other participant through the conversation delta, with no request of
    // their own to learn it.
    $delta = test()->withToken($asha)->getJson("/api/v1/conversations?since={$since}")->assertOk()->json();
    expect(conversationIn($delta, $cid)['avatar_url'])->toBe($stored);
});

it('refuses a member BEFORE a byte is processed, and mints nothing', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');
    ['token' => $outsider] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    postGroupAvatar($asha, $cid, Fx::upload(Fx::jpeg(1200, 900), 'nope.jpg'))
        ->assertStatus(422)
        ->assertJsonPath('error.fields.role', ['admin_required']);

    // The refusal cost the server nothing: no decode, no file, no storage. This is the
    // assertion the ordering exists for -- an unauthorised upload must not consume the budget
    // it was not allowed to spend.
    expect(groupAvatarFiles())->toBe([])
        ->and(groupState($cid))->toBe($before);

    // A non-participant is the indistinguishable 404, on the same terms the reference path
    // refuses one, and equally before any byte.
    postGroupAvatar($outsider, $cid, Fx::upload(Fx::jpeg(1200, 900), 'nope.jpg'))->assertNotFound();

    expect(groupAvatarFiles())->toBe([])
        ->and(groupState($cid))->toBe($before);
});

it('mints no system message when the upload produces the reference the group already holds', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $cid = (int) createGroup($ravi, [])->assertStatus(201)->json('conversation.id');

    postGroupAvatar($ravi, $cid, Fx::upload(Fx::jpeg(900, 900), 'one.jpg'))->assertNoContent();

    $url = (string) DB::table('conversations')->where('id', $cid)->value('avatar_url');
    $after = groupState($cid);

    /*
     * An upload mints a FRESH key, so re-uploading the same image is a different reference and
     * IS an event -- which is correct, and is why this case is set up by handing the resulting
     * reference back through the PUT rather than by uploading twice. What is asserted is the
     * guard itself: `IS DISTINCT FROM` decides on the stored VALUE, and it does not know or
     * care which of the two routes produced it.
     */
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/avatar", ['avatar_url' => $url])
        ->assertNoContent();

    expect(groupState($cid))->toBe($after)
        ->and(collect(systemEvents($cid))->where('k', SystemEvent::AVATAR_CHANGED))->toHaveCount(1);
});

it('leaves the stored value unchanged when an upload is refused on the user avatar terms', function (string $bytes, string $name) {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $cid = (int) createGroup($ravi, [], 'Sunday football', null, mintedAvatarUrl('keep'))
        ->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    postGroupAvatar($ravi, $cid, Fx::upload($bytes, $name))
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');

    // Refused on exactly the terms the user avatar path would have refused it, with the stored
    // value untouched and no system message minted.
    expect(groupState($cid))->toBe($before)
        ->and(DB::table('conversations')->where('id', $cid)->value('avatar_url'))
        ->toBe(mintedAvatarUrl('keep'));
})->with([
    'not an image' => [fn () => Fx::pdf(), 'doc.pdf'],
    'undecodable' => [fn () => Fx::truncatedJpeg(), 'broken.jpg'],
    'too many pixels' => [fn () => Fx::jpegClaiming(10_000, 6_000), 'bomb.jpg'],
]);

it('refuses an upload over the avatar byte cap, the same cap the user path enforces', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $cid = (int) createGroup($ravi, [])->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);
    $cap = (int) config('skein.avatar.max_bytes');

    postGroupAvatar($ravi, $cid, Fx::uploadOfSize(Fx::jpeg(400, 400), $cap + 1, 'huge.jpg'))
        ->assertStatus(422)
        ->assertJsonPath('error.fields.file', ['too_large']);

    // One cap and one set of accepted media types for both subjects: a group photograph and a
    // profile photograph differ in who may set them and in nothing else.
    expect(groupState($cid))->toBe($before)
        ->and(groupAvatarFiles())->toBe([]);
});

it('rejects an avatar upload on a DM entirely', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    // `ConversationGate::group()` filters `c.type = 'group'`, so a DM is the same 404 as a
    // conversation that does not exist -- which is `conversations_dm_has_no_title`'s rule
    // reaching this route without a predicate of its own, and without disclosing that the id
    // names a DM.
    postGroupAvatar($ravi, $cid, Fx::upload(Fx::jpeg(900, 900), 'dm.jpg'))->assertNotFound();

    expect(DB::table('conversations')->where('id', $cid)->value('avatar_url'))->toBeNull()
        ->and(groupAvatarFiles())->toBe([]);
});

it('leaves the PUT route and SetGroupAvatar untouched', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $cid = (int) createGroup($ravi, [])->assertStatus(201)->json('conversation.id');

    // The reference-taking route still takes a reference, still validates it the same way, and
    // still lives at the same address on a different verb.
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/avatar", ['avatar_url' => '/relative.png'])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');

    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/avatar", ['avatar_url' => mintedAvatarUrl('x')])
        ->assertNoContent();

    expect(DB::table('conversations')->where('id', $cid)->value('avatar_url'))->toBe(mintedAvatarUrl('x'))
        ->and(app('router')->getRoutes()->getByName('groups.avatar')->methods())->toBe(['PUT'])
        ->and(app('router')->getRoutes()->getByName('groups.avatar.upload')->methods())->toBe(['POST']);
});
