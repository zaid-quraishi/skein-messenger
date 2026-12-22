<?php

declare(strict_types=1);

use App\Actions\Conversations\MembershipTransaction;
use App\Models\Conversation;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Route;
use Illuminate\Testing\TestResponse;

/* Group invite links -- the code CRUD and the door it opens */

/** `GET /conversations/{id}/invite` -- the current code, admin only. */
function invRead(string $token, int|string $cid): TestResponse
{
    return test()->withToken($token)->getJson("/api/v1/conversations/{$cid}/invite");
}

/** `PUT /conversations/{id}/invite` -- mint fresh, always replacing. */
function invMint(string $token, int|string $cid): TestResponse
{
    return test()->withToken($token)->putJson("/api/v1/conversations/{$cid}/invite");
}

/** `DELETE /conversations/{id}/invite` -- revoke, idempotent. */
function invRevoke(string $token, int|string $cid): TestResponse
{
    return test()->withToken($token)->deleteJson("/api/v1/conversations/{$cid}/invite");
}

/** `GET /invites/{code}` -- the unauthenticated-by-relationship preview. */
function invPreview(string $token, string $code): TestResponse
{
    return test()->withToken($token)->getJson("/api/v1/invites/{$code}");
}

/** `POST /invites/{code}` -- walk through the door. */
function invJoin(string $token, string $code): TestResponse
{
    return test()->withToken($token)->postJson("/api/v1/invites/{$code}");
}

/** A fresh code for a group, as its admin. */
function invCodeFor(string $adminToken, int $cid): string
{
    return (string) invMint($adminToken, $cid)->assertOk()->json('code');
}

it('mints, reads back and resets one code, killing the old one and writing no history', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    signIn('asha@example.com', 'asha');
    ['token' => $stranger] = signIn('inv-stranger@example.com', 'inv_stranger');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    // A group carries no code until an admin asks for one: the column is null, and the read
    // says so rather than inventing one on demand. Minting is the only way a code comes into
    // existence, so a group that was never shared cannot be joined by anybody holding
    // anything.
    invRead($ravi, $cid)->assertOk()->assertExactJson(['code' => null]);

    // Everything a code operation could possibly write, captured before any of the three verbs
    // runs.
    $before = groupState($cid);

    $first = invCodeFor($ravi, $cid);

    // 16 CSPRNG bytes, base64url, unpadded: 22 characters from the alphabet a URL carries
    // without escaping. 128 bits is the pairing secret's own entropy class -- guessing is not
    // a threat this surface has to price.
    expect($first)->toHaveLength(22)
        ->and($first)->toMatch('/^[A-Za-z0-9_-]{22}$/');

    // The read is the mint's own answer, not a second code: minting stores, it does not merely
    // return.
    expect(invRead($ravi, $cid)->assertOk()->json('code'))->toBe($first);

    $second = invCodeFor($ravi, $cid);

    // "Create link" and "reset link" are ONE verb. There is a single column, so a window in
    // which two codes are simultaneously valid is unrepresentable rather than merely checked
    // -- which is what makes an admin's reaction to a leak instantaneous instead of eventually
    // consistent.
    expect($second)->not->toBe($first)
        ->and(invRead($ravi, $cid)->assertOk()->json('code'))->toBe($second);

    // The replaced code is now indistinguishable from one that never existed, on both doors.
    $never = str_repeat('z', 22);

    expect(invPreview($stranger, $first)->assertNotFound()->getContent())
        ->toBe(invPreview($stranger, $never)->assertNotFound()->getContent())
        ->and(invJoin($stranger, $first)->assertNotFound()->getContent())
        ->toBe(invJoin($stranger, $never)->assertNotFound()->getContent());

    // ...and the live one still works, so the 404s above are the code's death and not the door
    // being shut.
    invPreview($stranger, $second)->assertOk();

    // The point of the whole test. Three reads, two mints and four refusals later: no message
    // minted, no `seq` or `rev` consumed, `updated_at` untouched, not one participant row
    // altered. Devices have nothing to refresh because the code is served in no delta, so
    // there is nothing for history to announce.
    expect(groupState($cid))->toBe($before)
        ->and(systemEvents($cid))->toHaveCount(1);
});

it('refuses the three verbs to a member and folds every other caller into the nonexistent', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');
    ['token' => $stranger, 'user' => $strangerUser] = signIn('inv-stranger@example.com', 'inv_stranger');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    /*
     * Asha is a current participant holding `member`. She already holds the roster and her own
     * role, so there is nothing left for a refusal to conceal and the server may say WHY --
     * 422 `admin_required`, which is permanent under the envelope's classification, so a
     * client outbox drops it instead of retrying an authorisation that will never change on
     * its own.
     */
    foreach ([invRead($asha, $cid), invMint($asha, $cid), invRevoke($asha, $cid)] as $refusal) {
        $refusal->assertStatus(422)
            ->assertJsonPath('error.code', 'validation_failed')
            ->assertJsonPath('error.fields', ['role' => ['admin_required']]);
    }

    /*
     * The stranger gets the opposite treatment, and the comparison is on RAW bytes rather than
     * a decoded array: status, code, message and the absence of any `fields` key must all
     * match, and a decoded comparison would let a distinguishing field slip in unnoticed. "Not
     * yours" and "no such thing" are one refusal, so the route cannot be walked to discover
     * which group ids exist.
     */
    $absent = 999999;

    expect(invRead($stranger, $cid)->assertNotFound()->getContent())
        ->toBe(invRead($stranger, $absent)->assertNotFound()->getContent())
        ->and(invMint($stranger, $cid)->assertNotFound()->getContent())
        ->toBe(invMint($stranger, $absent)->assertNotFound()->getContent())
        ->and(invRevoke($stranger, $cid)->assertNotFound()->getContent())
        ->toBe(invRevoke($stranger, $absent)->assertNotFound()->getContent());

    /* A DM the caller does participate in folds there too, and that is the subtle one. */
    $dmCid = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $strangerUser->id])
        ->assertOk()->json('conversation.id');

    expect(invRead($ravi, $dmCid)->assertNotFound()->getContent())
        ->toBe(invRead($ravi, $absent)->assertNotFound()->getContent());

    // Nine refusals, and not one of them wrote anything.
    expect(groupState($cid))->toBe($before);
});

it('admits a stranger holding the code as a member, minting one member_joined that names them', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['token' => $stranger, 'user' => $strangerUser] = signIn('inv-stranger@example.com', 'inv_stranger');

    // group_created at seq 1, then two messages: last_seq 3, and history the joiner had no
    // part in.
    $cid = (int) Conversation::factory()->group($raviUser, $ashaUser)->withMessages(2)->create()->id;

    $code = invCodeFor($ravi, $cid);

    $preview = invPreview($stranger, $code)->assertOk()->json();

    expect(array_keys($preview))->toBe(['title', 'avatar_url', 'member_count'])
        ->and($preview)->not->toHaveKey('id')
        ->and($preview)->not->toHaveKey('conversation_id')
        ->and($preview['title'])->toBe('Sunday football')
        ->and($preview['avatar_url'])->toBeNull()
        ->and($preview['member_count'])->toBe(2);

    // The join answers with `addParticipant`'s payload exactly -- the roster the caller needs
    // to render what they just walked into, without a second request that would race the
    // change it is describing.
    $joined = invJoin($stranger, $code)->assertOk()->json();

    expect($joined['conversation']['id'])->toBe($cid)
        ->and(array_column($joined['users'], 'id'))
        ->toBe([(int) $raviUser->id, (int) $ashaUser->id, (int) $strangerUser->id]);

    // Role `member`, always. There is no code that admits an admin, so a leaked link can never
    // hand over the group.
    $row = DB::table('participants')->where('conversation_id', $cid)
        ->where('user_id', $strangerUser->id)->first();

    expect($row->role)->toBe('member')
        ->and($row->left_at)->toBeNull();

    /*
     * `member_joined` is `member_left`'s shape at the opposite door: the arrival has no adder,
     * so the joiner is the ACTOR and there is no target at all. The absent `t` is asserted,
     * not merely unread -- a body carrying `"t":[joiner]` would make every client render
     * "somebody added them" with no way to say who.
     */
    $events = systemEvents($cid);

    expect($events)->toHaveCount(2)
        ->and($events[1]['k'])->toBe(SystemEvent::MEMBER_JOINED)
        ->and($events[1]['a'])->toBe((int) $strangerUser->id)
        ->and($events[1])->not->toHaveKey('t')
        ->and($events[1]['seq'])->toBe(4);

    /*
     * And the arrival is a plain first sight: no history copy, no back-fill, no per-member
     * visibility window.
     */
    $batch = batchFor(sync($stranger, [], limit: 200), $cid);

    expect($batch)->not->toBeNull()
        ->and($batch['messages'])->toHaveCount(4)
        ->and($batch['messages'][0]['seq'])->toBe(1)
        ->and($batch['last_seq'])->toBe(4);
});

it('makes a revoked code a nonexistent code, and revoking again a silent success', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $stranger] = signIn('inv-stranger@example.com', 'inv_stranger');

    $cid = (int) createGroup($ravi)->assertStatus(201)->json('conversation.id');

    $code = invCodeFor($ravi, $cid);
    invPreview($stranger, $code)->assertOk();

    $before = groupState($cid);

    invRevoke($ravi, $cid)->assertNoContent();

    // Both doors, one refusal, indistinguishable from a code nobody ever minted.
    $never = str_repeat('z', 22);

    expect(invPreview($stranger, $code)->assertNotFound()->getContent())
        ->toBe(invPreview($stranger, $never)->assertNotFound()->getContent())
        ->and(invJoin($stranger, $code)->assertNotFound()->getContent())
        ->toBe(invJoin($stranger, $never)->assertNotFound()->getContent());

    /*
     * Idempotent, and for a structural reason worth stating: the revoke's `UPDATE` carries no
     * `IS DISTINCT FROM` guard, so it matches the row even when `invite_code` is already null.
     * Zero rows therefore means "unauthorised" and never "nothing to do", which is what lets
     * revocation repeat without a special case -- and what keeps a member's second revoke
     * reporting `admin_required` rather than a false success.
     */
    invRevoke($ravi, $cid)->assertNoContent();
    invRevoke($ravi, $cid)->assertNoContent();

    expect(invRead($ravi, $cid)->assertOk()->json('code'))->toBeNull()
        ->and(groupState($cid))->toBe($before);
});

it('enforces the participant cap at the invite door, naming the code as the field that failed', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $newcomer, 'user' => $newcomerUser] = signIn('inv-newcomer@example.com', 'inv_newcomer');

    // Creator plus 499 = exactly the cap, the shape `GroupCapTest` fills for the addition
    // path.
    $cid = (int) Conversation::factory()->group($raviUser)->withMembers(499)->create()->id;

    expect(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->count())
        ->toBe(MembershipTransaction::CAP);

    $code = invCodeFor($ravi, $cid);

    // The preview still works at the cap -- a full group is not a secret, and a holder of the
    // link is entitled to learn why the tap will fail.
    expect(invPreview($newcomer, $code)->assertOk()->json('member_count'))->toBe(500);

    $before = groupState($cid);

    /*
     * `requireRoom` is called from inside the write closure with the field name `code`,
     * because that is the input the client supplied: the addition path blames `username` for
     * the same condition, and a client rendering the refusal against the field it sent needs
     * the two to differ. The rule name carries the limit so no client hard-codes 500 into its
     * own copy.
     */
    invJoin($newcomer, $code)->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.code', ['group_full']);

    // The allocation rolled back with everything else: a refused join consumes no `seq`, mints
    // no message and leaves no half-written participant row.
    expect(groupState($cid))->toBe($before)
        ->and(DB::table('participants')->where('conversation_id', $cid)
            ->where('user_id', $newcomerUser->id)->exists())->toBeFalse();
});

it('reactivates a returning member on the one row, with a reset role and fresh tenure', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    // group_created at seq 1 plus 130 messages: last_seq 131, so a watermark at 120 leaves
    // eleven rows genuinely unread.
    $cid = (int) Conversation::factory()->group($raviUser, $ashaUser)->withMessages(130)->create()->id;

    test()->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['seq' => 120])
        ->assertNoContent();

    $joinedAtBefore = DB::table('participants')->where('conversation_id', $cid)
        ->where('user_id', $ashaUser->id)->value('joined_at');

    // Ravi keeps `admin`, so the departure triggers no succession and the only events in play
    // are the two this test is about.
    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")
        ->assertNoContent();

    // The leaver's own watermark is not advanced by the message announcing her departure: the
    // participants write runs first, so `left_at IS NULL` on the advance already matches
    // nothing. No branch expresses that; the ordering does.
    expect((int) DB::table('participants')->where('conversation_id', $cid)
        ->where('user_id', $ashaUser->id)->value('last_read_seq'))->toBe(120);

    $code = invCodeFor($ravi, $cid);

    invJoin($asha, $code)->assertOk()->assertJsonPath('conversation.id', $cid);

    $row = DB::table('participants')->where('conversation_id', $cid)
        ->where('user_id', $ashaUser->id)->first();

    expect(DB::table('participants')->where('conversation_id', $cid)
        ->where('user_id', $ashaUser->id)->count())->toBe(1)
        ->and($row->left_at)->toBeNull()
        // Role resets to `member`. An ex-admin returning through a link regains nothing by
        // having once held it.
        ->and($row->role)->toBe('member')
        // Fresh tenure. `joined_at` is `clock_timestamp()`, not `now()` -- the whole feature
        // test runs inside one wrapping transaction, so `now()` would tie the rejoin to the
        // creation it must postdate, and succession orders by exactly this column.
        ->and($row->joined_at)->toBeGreaterThan($joinedAtBefore);

    // Her arrival is announced exactly once, naming her as the actor.
    $events = systemEvents($cid);

    expect(array_column($events, 'k'))
        ->toBe([SystemEvent::GROUP_CREATED, SystemEvent::MEMBER_LEFT, SystemEvent::MEMBER_JOINED])
        ->and($events[2]['a'])->toBe((int) $ashaUser->id)
        ->and($events[2])->not->toHaveKey('t');

    expect((int) $row->last_read_seq)->toBe(120)
        ->and((int) $row->last_read_seq)->toBeLessThan($events[2]['seq'])
        // And she is unread for her own arrival, exactly as an ADDED member is.
        ->and((int) DB::table('conversations')->where('id', $cid)->value('last_seq') - 120)
        ->toBeGreaterThan(0);
});

it('lets a current member present the code, naming the conversation and changing nothing', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $code = invCodeFor($ravi, $cid);

    $before = groupState($cid);

    /*
     * "Open the group I'm in" is the only sane meaning of that tap, so it succeeds rather than
     * 409-ing. The mechanism is the `ON CONFLICT ... WHERE participants.left_at IS NOT NULL`
     * guard matching nothing, which routes into `MembershipUnchanged` -- a deliberate
     * rollback, not a failure -- so the allocation step 1 already made is discarded along with
     * it.
     */
    invJoin($asha, $code)->assertOk()
        ->assertJsonPath('conversation.id', $cid);

    // No `seq`, no `rev`, no `updated_at`, no role change, no fresh `joined_at`, no message. A
    // retry after a lost response is therefore free, which is the property that matters: the
    // client cannot tell its first join from its second, and neither can the group.
    expect(groupState($cid))->toBe($before)
        ->and(systemEvents($cid))->toHaveCount(1);

    // Belt and braces on the one column `groupState` would report as a change only if the
    // whole participants row shifted: a redundant join must not re-stamp tenure, which would
    // silently reorder succession.
    expect(DB::table('participants')->where('conversation_id', $cid)
        ->where('user_id', $ashaUser->id)->value('joined_at'))
        ->toBe($before['participants'][1]['joined_at']);
});

it('prices the two code-taking routes in their own bucket and leaves the admin verbs on the blanket one', function () {
    /*
     * A 128-bit code is not guessable, so this limiter does not price guessing: it prices the
     * 404 PROBE.
     */
    expect(Route::getRoutes()->getByName('invites.join')->middleware())
        ->toContain('throttle:invite')
        ->and(Route::getRoutes()->getByName('invites.preview')->middleware())
        ->toContain('throttle:invite');

    // The three admin verbs deliberately do NOT ride it. They are conversation- scoped and
    // already gated on current admin membership, so a bucket sized for anonymous probing would
    // only throttle the one caller entitled to act.
    foreach (['groups.invite', 'groups.invite.reset', 'groups.invite.revoke'] as $name) {
        expect(Route::getRoutes()->getByName($name)->middleware())
            ->not->toContain('throttle:invite');
    }
});
