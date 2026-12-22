<?php

declare(strict_types=1);

use App\Actions\Users\DeleteAccount;
use App\Actions\Users\UpdateDisplayName;
use App\Actions\Users\UploadAvatar;
use App\Exceptions\ApiException;
use App\Jobs\EraseSavedMessages;
use App\Models\User;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;
use Tests\Feature\Attachments\MediaFixtures as Fx;
use Tests\Support\Scheduling;

function deleteAccount(string $token, string $confirm): TestResponse
{
    return test()->withToken($token)->deleteJson('/api/v1/users/me', ['confirm' => $confirm]);
}

it('confirms the contract before touching anything: required, mismatch, and the typed username succeeding', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    deleteAccount($ravi, '')->assertStatus(422)->assertJsonPath('error.fields.confirm', ['required']);
    deleteAccount($ravi, 'not_ravi')->assertStatus(422)->assertJsonPath('error.fields.confirm', ['mismatch']);

    expect(DB::table('users')->where('username', 'ravi_k')->whereNull('deleted_at')->exists())->toBeTrue();

    // Trimmed, one leading `@` stripped, case-insensitive.
    deleteAccount($ravi, '  @Ravi_K  ')->assertNoContent();

    expect(DB::table('users')->where('username', 'ravi_k')->whereNotNull('deleted_at')->exists())->toBeTrue();
});

it('shows the peer the tombstone -- nulled fields, deleted:true, the handle kept', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId] = pair();

    deleteAccount($asha, 'asha')->assertNoContent();

    $payload = delta($ravi);
    $tombstone = collect($payload['users'])->firstWhere('id', $ashaId);

    expect($tombstone)->not->toBeNull()
        ->and($tombstone['username'])->toBeNull()
        ->and($tombstone['display_name'])->toBeNull()
        ->and($tombstone['avatar_url'])->toBeNull()
        ->and($tombstone['about'])->toBeNull()
        ->and($tombstone['deleted'])->toBeTrue();
});

it('never reclaims the handle: a fresh signup with the deleted username is refused', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    deleteAccount($ravi, 'ravi_k')->assertNoContent();

    $code = issueCode('somebody-else@example.com');
    $token = (string) test()->postJson('/api/v1/auth/verify', [
        'email' => 'somebody-else@example.com',
        'code' => $code,
        'device' => ['name' => 'New Phone', 'platform' => 'android'],
    ])->assertOk()->json('token');

    test()->withToken($token)->postJson('/api/v1/auth/profile', [
        'username' => 'ravi_k',
        'display_name' => 'Impostor',
    ])->assertStatus(409)->assertJsonPath('error.code', 'username_taken');
});

it('frees the email: a fresh signup under the deleted address creates a NEW account', function () {
    ['token' => $ravi, 'user' => $originalUser] = signIn('ravi@example.com', 'ravi_k');
    deleteAccount($ravi, 'ravi_k')->assertNoContent();

    expect(DB::table('users')->where('id', $originalUser->id)->value('email'))->toBeNull();

    // The SAME address, all the way through a second signup -- this is only possible because
    // DeleteAccount nulled the column: RegisterDevice's `INSERT ... ON CONFLICT (email) DO
    // NOTHING` would otherwise collide.
    $second = signIn('ravi@example.com', 'ravi_returns', 'A Different Phone');

    expect((int) $second['user']->id)->not->toBe((int) $originalUser->id)
        ->and($second['user']->email)->toBe('ravi@example.com')
        ->and(DB::table('users')->where('email', 'ravi@example.com')->count())->toBe(1);
});

it('revokes every device: the old token is refused, and the row shows why', function () {
    ['token' => $ravi, 'user' => $raviUser, 'device_id' => $deviceId] = signIn('ravi@example.com', 'ravi_k');

    deleteAccount($ravi, 'ravi_k')->assertNoContent();

    $device = DB::table('devices')->where('id', $deviceId)->first();
    expect($device->revoked_at)->not->toBeNull()
        ->and($device->push_token)->toBeNull()
        ->and(DB::table('personal_access_tokens')->where('device_id', $deviceId)->count())->toBe(0);

    // The ordinary repeat: no new error code, just the 401 every expired-token caller already
    // gets.
    test()->withToken($ravi)->getJson('/api/v1/conversations')
        ->assertStatus(401)->assertJsonPath('error.code', 'unauthenticated');

    deleteAccount($ravi, 'ravi_k')->assertStatus(401);
});

it("keeps the deleted user's sent messages readable by their recipient", function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    send($asha, $cid, 'landing at 6, see you soon')->assertStatus(201);

    deleteAccount($asha, 'asha')->assertNoContent();

    // Search rather than /sync (a request-body POST with its own cursor shape this test does
    // not need to reconstruct): both are read paths through MessageSerialiser, and search is
    // the simpler one to drive.
    $results = searchApi($ravi, 'landing')->assertOk()->json('results');
    $message = collect($results)->firstWhere('message.body', 'landing at 6, see you soon');

    expect($message)->not->toBeNull()
        ->and((int) $message['message']['sender_id'])->toBe($ashaId);

    // `GET /users?ids=` is how the client resolves that sender_id to a name -- it must serve
    // the tombstone, not 404.
    $resolved = test()->withToken($ravi)->getJson('/api/v1/users?ids='.$ashaId)->assertOk()->json('users');
    expect($resolved)->toHaveCount(1)
        ->and($resolved[0]['deleted'])->toBeTrue()
        ->and($resolved[0]['username'])->toBeNull();
});

it('leaves a group intact for the members who remain, promoting a successor when the sole admin deletes', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['user' => $boUser] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    deleteAccount($ravi, 'ravi_k')->assertNoContent();

    $roster = test()->withToken($asha)->getJson("/api/v1/conversations/{$cid}/participants")->assertOk()->json();
    $roles = array_column($roster['participants'], 'role', 'user_id');

    // Ravi is gone from the roster (he left, same as any other departure) but the group
    // survives with its other two members, and asha -- the longer-standing of the two
    // remaining, per LeaveGroup's own tie-break -- was promoted so the group is never left
    // without an admin.
    expect($roster['participants'])->toHaveCount(2)
        ->and($roles)->not->toHaveKey((int) $raviUser->id)
        ->and($roles[(int) $ashaUser->id])->toBe('admin')
        ->and($roles[(int) $boUser->id])->toBe('member');

    $events = collect(systemEvents($cid))->pluck('k');
    expect($events)->toContain('member_left')->toContain('member_promoted');

    // The departed member's OWN participant row survives (left_at set, not deleted) -- same
    // guarantee GroupParticipantsEndpointTest pins for an ordinary removal, so their past
    // messages keep an attributable row.
    expect(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $raviUser->id)->count())
        ->toBe(1);
});

it("names a deleted GROUP member on a peer's delta even without a shared DM (census 3)", function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['token' => $bo] = signIn('bo@example.com', 'bo_carter');

    createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201);

    // bo and asha share ONLY the group -- no DM -- so `$always`/`$changed` in
    // referencedUsers() (which read a group's payload of ONLY THE CALLER'S OWN participant
    // row) never see asha's id from bo's page at all. That is exactly the gap
    // `deletedGroupMembers()` exists to close.
    $cursor = agePriorState();

    deleteAccount($asha, 'asha')->assertNoContent();

    $payload = delta($bo, ['since' => $cursor]);
    $tombstone = collect($payload['users'])->firstWhere('id', (int) $ashaUser->id);

    expect($tombstone)->not->toBeNull()
        ->and($tombstone['deleted'])->toBeTrue()
        ->and($tombstone['username'])->toBeNull();
});

it('nulls the username on a contact card whose subject was deleted', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();
    ['token' => $lila, 'user' => $lilaUser] = signIn('lila-card@example.com', 'lila_card');

    $id = (int) test()->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/messages", [
        'v' => 1,
        't' => 'msg.send',
        'client_id' => (string) Str::uuid(),
        'cid' => (string) $cid,
        'd' => ['type' => 'contact', 'contact' => ['user_id' => $lilaUser->id]],
    ])->assertCreated()->json('d.message_id');

    deleteAccount($lila, 'lila_card')->assertNoContent();

    $row = pollMessage($asha, $cid, $id);

    expect($row['contact']['user_id'])->toBe((string) $lilaUser->id)
        ->and($row['contact']['username'])->toBeNull()
        ->and($row['contact']['display_name'])->toBeNull()
        ->and($row['contact']['avatar_url'])->toBeNull()
        ->and($row['contact']['deleted'])->toBeTrue();
});

it('nulls the username of a deleted viewer in a story\'s viewer list', function () {
    ['ravi' => $ravi, 'asha' => $mo, 'asha_id' => $moId] = pair();

    $id = (int) test()->withToken($ravi)->postJson('/api/v1/stories', ['body' => 'viewers test', 'palette' => 3])
        ->assertCreated()->json('story.id');

    test()->withToken($mo)->postJson("/api/v1/stories/{$id}/view")->assertNoContent();

    deleteAccount($mo, 'asha')->assertNoContent();

    $viewers = test()->withToken($ravi)->getJson("/api/v1/stories/{$id}/viewers")->assertOk()->json('viewers');
    $viewer = collect($viewers)->firstWhere('user_id', (string) $moId);

    expect($viewer)->not->toBeNull()
        ->and($viewer['username'])->toBeNull()
        ->and($viewer['display_name'])->toBeNull()
        ->and($viewer['avatar_url'])->toBeNull()
        ->and($viewer['deleted'])->toBeTrue();
});

it('is unresolvable by username, the same 404 a nonexistent handle gets', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    deleteAccount($ravi, 'ravi_k')->assertNoContent();

    ['token' => $asha] = signIn('asha@example.com', 'asha');

    test()->withToken($asha)->getJson('/api/v1/users?username=ravi_k')->assertStatus(404);
});

it('deletes an unpromoted scheduled message rather than letting it send as a deleted account', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    Scheduling::park($asha, $cid, 'reminder that never should have sent', Scheduling::at(3600))
        ->assertStatus(202);

    expect(DB::table('scheduled_messages')->where('conversation_id', $cid)->count())->toBe(1);

    deleteAccount($asha, 'asha')->assertNoContent();

    expect(DB::table('scheduled_messages')->where('conversation_id', $cid)->count())->toBe(0);

    Scheduling::makeDue();
    Scheduling::promote();

    expect(DB::table('messages')->where('conversation_id', $cid)->where('body', 'reminder that never should have sent')->count())
        ->toBe(0);
});

it('sweeps a CANCELLED scheduled message too, not only an unpromoted one', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();
    $clientId = (string) Str::uuid();

    Scheduling::park($asha, $cid, 'cancelled before deletion', Scheduling::at(3600), $clientId)
        ->assertStatus(202);

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/scheduled/{$clientId}")
        ->assertNoContent();

    expect(DB::table('scheduled_messages')->where('client_id', $clientId)->whereNotNull('canceled_at')->exists())
        ->toBeTrue();

    deleteAccount($asha, 'asha')->assertNoContent();

    // The old `WHERE canceled_at IS NULL AND promoted_at IS NULL` kept this row forever --
    // nothing else ever sweeps scheduled_messages, so a cancelled row survived every deletion,
    // sender_id and all.
    expect(DB::table('scheduled_messages')->where('sender_id', User::where('username', 'asha')->value('id'))->exists())
        ->toBeFalse();
});

it('races a second call to the row lock and settles on 204 with no second effect', function () {
    Queue::fake();

    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    signIn('ravi@example.com', null, 'Second Phone');

    ['user' => $asha] = signIn('asha@example.com', 'asha');
    $cid = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $asha->id])
        ->json('conversation.id');

    app(DeleteAccount::class)->handle($raviUser->fresh(), 'ravi_k');

    $deletedAt = DB::table('users')->where('id', $raviUser->id)->value('deleted_at');
    expect($deletedAt)->not->toBeNull();

    $conversationsTouchedOnce = DB::table('conversations')->where('id', $cid)->value('updated_at');

    // The row-lock no-op: nothing re-nulled, no second device revocation, no second
    // EraseSavedMessages dispatch.
    app(DeleteAccount::class)->handle($raviUser->fresh(), 'ravi_k');

    expect(DB::table('users')->where('id', $raviUser->id)->value('deleted_at'))->toBe($deletedAt)
        ->and(DB::table('conversations')->where('id', $cid)->value('updated_at'))->toBe($conversationsTouchedOnce);

    Queue::assertPushed(EraseSavedMessages::class, 1);
});

it('survives an unreachable Reverb: a device revocation that cannot broadcast still runs every OTHER after-commit effect', function () {
    Storage::fake('local');
    Queue::fake([EraseSavedMessages::class]);

    ['ravi' => $ravi] = pair();

    $avatarUrl = (string) Fx::request()->withToken($ravi)
        ->post('/api/v1/me/avatar', ['file' => Fx::upload(Fx::jpeg(120, 120), 'me.jpg')])
        ->assertOk()->json('user.avatar_url');

    // `{ab}/{uuid}` -- the same prefix strip `avatarKey()` in AvatarUploadTest.php does,
    // inlined rather than shared: a helper declared in a test file is only visible to files
    // loaded into the same process, and both files already declare their own
    // `avatarKey`-shaped thing under names that would collide if this one reused theirs.
    $urlPrefix = 'http://localhost/api/v1/avatars/';
    expect($avatarUrl)->toStartWith($urlPrefix);
    $avatarKey = UploadAvatar::PATH.substr($avatarUrl, strlen($urlPrefix));
    expect(Fx::disk()->exists($avatarKey))->toBeTrue();

    // ConnectionRevoked (ShouldBroadcastNow) fires inside RevokeDevice's afterCommit callback
    // -- this makes that dispatch throw BroadcastException, exactly as
    // PusherBroadcaster::broadcast() does against an unreachable Reverb, WITHOUT faking the
    // whole Event system (which would hide the very afterCommit-ordering bug this test exists
    // to catch).
    throwingBroadcaster();

    deleteAccount($ravi, 'ravi_k')->assertNoContent();

    // The rest of DeleteAccount's own after-commit work -- registered on the ROOT transaction
    // record, staged and run AFTER RevokeDevice's nested one -- must not have been skipped by
    // the throw above.
    Queue::assertPushed(EraseSavedMessages::class, 1);
    expect(Fx::disk()->exists($avatarKey))->toBeFalse();
});

it('stamps deleted_at with the REAL time, not the wrapping transaction\'s start time', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    // `SELECT now()` here and every later `now()` in this test return the same instant:
    // Postgres's `now()` is pinned to the top-level transaction's start, and this whole test
    // runs inside RefreshDatabase's one wrapping transaction. `sleep()` is real wall-clock time
    // regardless.
    $txStart = (string) DB::selectOne('SELECT now() AS t')->t;

    sleep(1);
    usleep(200_000);

    deleteAccount($ravi, 'ravi_k')->assertNoContent();

    $deletedAt = (string) DB::table('users')->where('id', $raviUser->id)->value('deleted_at');

    $gap = (float) DB::selectOne(
        'SELECT EXTRACT(EPOCH FROM (?::timestamptz - ?::timestamptz)) AS gap',
        [$deletedAt, $txStart],
    )->gap;

    expect($gap)->toBeGreaterThanOrEqual(1.0);
});

it('refuses a profile write already in flight when the account is deleted mid-request, and unlinks the file it just stored', function () {
    Storage::fake('local');

    ['ravi' => $ravi, 'ravi_id' => $raviId] = pair();
    $raviUser = User::query()->findOrFail($raviId);

    // Sets `deleted_at` directly, bypassing `DeleteAccount::handle()` entirely: what is under
    // test is the UPDATE's own guard, not whether DeleteAccount's other side effects ran, and
    // this is the same shortcut `DeletedAccountAuthTest` uses for the same reason.
    DB::update('UPDATE users SET deleted_at = now() WHERE id = :id', ['id' => $raviUser->id]);

    expect(fn () => app(UpdateDisplayName::class)->handle(
        $raviUser->fresh(),
        ['display_name' => 'Should Not Land'],
    ))->toThrow(ApiException::class);

    expect(DB::table('users')->where('id', $raviUser->id)->value('display_name'))->toBe('Ravi Kulkarni');

    expect(fn () => app(UploadAvatar::class)->handle(
        $raviUser->fresh(),
        Fx::upload(Fx::jpeg(120, 120), 'me.jpg'),
    ))->toThrow(ApiException::class);

    expect(DB::table('users')->where('id', $raviUser->id)->value('avatar_url'))->toBeNull();

    // The file `store()` wrote before the UPDATE's guard refused it must not be left behind:
    // exactly one avatar file exists on the fake disk (zero would also be correct evidence
    // that store() itself never ran, but the real claim under test is that a WRITTEN file gets
    // unlinked, not that none was ever written -- so assert the disk is EMPTY under
    // `avatars/`, which is only true if the orphan was cleaned up).
    expect(Storage::disk('local')->allFiles('avatars'))->toBe([]);
});

it("guards the migration's down(): it refuses to roll back once an account is deleted", function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    deleteAccount($ravi, 'ravi_k')->assertNoContent();

    $migration = require database_path('migrations/2026_09_18_100000_add_deleted_at_to_users.php');

    expect(fn () => $migration->down())
        ->toThrow(RuntimeException::class, 'Cannot roll back add_deleted_at_to_users');

    // Nothing about the schema moved -- the guard is the FIRST statement down() runs after
    // `SET lock_timeout`, before any DROP.
    expect(DB::table('users')->where('id', User::where('username', 'ravi_k')->value('id'))->value('email'))
        ->toBeNull();
});
