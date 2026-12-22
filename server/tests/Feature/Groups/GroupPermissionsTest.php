<?php

declare(strict_types=1);

use App\Actions\Conversations\SetGroupPermission;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;
use Tests\Support\Scheduling;
use Tests\Support\Sweeps;

/* Group permissions -- two flags, recorded in one place, enforced in three */

/** `PUT /conversations/{id}/permissions` -- `{setting, value}`, one setting per call. */
function gpSet(string $token, int $cid, mixed $setting, mixed $value): TestResponse
{
    return test()->withToken($token)->putJson("/api/v1/conversations/{$cid}/permissions", [
        'setting' => $setting,
        'value' => $value,
    ]);
}

/**
 * The two flags as STORED, which is the only copy that decides anything. The delta's copy is
 * asserted separately and against this one.
 *
 * @return array{members_can_send: bool, members_can_edit_info: bool}
 */
function gpFlags(int $cid): array
{
    $row = DB::table('conversations')->where('id', $cid)
        ->select('members_can_send', 'members_can_edit_info')->first();

    return [
        'members_can_send' => (bool) $row->members_can_send,
        'members_can_edit_info' => (bool) $row->members_can_edit_info,
    ];
}

/**
 * The structured log written while `$work` ran -- `promotionLogDuring()`'s shape, renamed for
 * the collision reason above. The promoter reports a permanent refusal nowhere else: the
 * scheduled row records only that it is finished with, and `sched.refused` is what says WHY it
 * is finished with.
 */
function gpLogDuring(callable $work): string
{
    return Sweeps::logDuring($work);
}

it('mints one permissions_changed for a change, carries both flags to every participant, and does nothing at all for a repeat', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    gpSet($ravi, $cid, 'members_can_send', false)->assertNoContent();

    /*
     * Exactly one event, at the `seq` the group's creation left free, carrying the setting and
     * its new value as one machine-readable token. `off` rather than `false` and `=` rather
     * than a second key, because the reading client splits once and renders a sentence -- the
     * same discipline `timer_changed` follows. No `t`, no `r`: the event names no participant
     * and implies no role.
     */
    expect(systemEvents($cid))->toBe([
        ['seq' => 1, 'k' => SystemEvent::GROUP_CREATED, 'a' => (int) $raviUser->id, 'v' => 'Sunday football'],
        ['seq' => 2, 'k' => SystemEvent::PERMISSIONS_CHANGED, 'a' => (int) $raviUser->id, 'v' => 'members_can_send=off'],
    ]);

    // The stored truth, and the copy the OTHER participant is handed without a request of
    // their own: the client gates its composer on what the delta already carries rather than
    // on a roster read it would have to make first.
    expect(gpFlags($cid))->toBe(['members_can_send' => false, 'members_can_edit_info' => false]);

    $row = conversationIn(delta($asha), $cid);

    expect($row['members_can_send'])->toBeFalse()
        ->and($row['members_can_edit_info'])->toBeFalse()
        // Untouched: the other flag defaults closed and this operation writes ONE column, so a
        // change to `members_can_send` cannot carry its sibling along with it.
        ->and($row['last_seq'])->toBe(2);

    $after = groupState($cid);

    /*
     * The repeat. `IS DISTINCT FROM` makes step 1 match nothing, `refuse()` finds an entitled
     * admin with nothing to do, and the whole transaction -- allocation included -- rolls
     * back. So this succeeds while consuming no `seq`, no `rev`, and not even an `updated_at`
     * bump that would page the row into every device's delta for no reason.
     */
    gpSet($ravi, $cid, 'members_can_send', false)->assertNoContent();

    expect(groupState($cid))->toBe($after)
        ->and(gpFlags($cid))->toBe(['members_can_send' => false, 'members_can_edit_info' => false])
        ->and(collect(systemEvents($cid))->where('k', SystemEvent::PERMISSIONS_CHANGED))->toHaveCount(1);
});

it('refuses a member send in an announcement group, lets the admin through, and reopens on the flag', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    gpSet($ravi, $cid, 'members_can_send', false)->assertNoContent();

    $closed = groupState($cid);

    // 422 with the field naming the CONVERSATION, not the role: the sender's role is fine
    // everywhere else in this group, and what refused them is a property of the conversation
    // they are sending to.
    send($asha, $cid, 'is this thing on', (string) Str::uuid())
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.conversation', ['admins_only']);

    /*
     * The refusal is a conjunct of the allocating statement, so zero rows means nothing was
     * allocated -- not a message, not a `seq`, not a `rev`, and no chat-list movement that
     * would float a group to the top of every device's list to announce a send that never
     * happened.
     */
    expect(groupState($cid))->toBe($closed);

    // The admin is untouched by the flag, and the system message the closing minted is the
    // only thing between the two sends.
    $adminSeq = (int) send($ravi, $cid, 'announcement')->assertCreated()->json('d.seq');

    expect($adminSeq)->toBe((int) $closed['conversation']['last_seq'] + 1);

    // And reopening restores the member with nothing to invalidate: no cache, no derived
    // column, no push. The very next attempt succeeds.
    gpSet($ravi, $cid, 'members_can_send', true)->assertNoContent();

    send($asha, $cid, 'back in the room')->assertCreated();

    expect(DB::table('messages')->where('conversation_id', $cid)->where('type', 'text')->count())->toBe(2);
});

it('answers a refused member and a stranger with different codes, both permanent', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');
    ['token' => $stranger] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    gpSet($ravi, $cid, 'members_can_send', false)->assertNoContent();

    $refused = send($asha, $cid, 'let me in', (string) Str::uuid());
    $absent = send($stranger, $cid, 'let me in', (string) Str::uuid());

    expect($refused->json('error.code'))->toBe('validation_failed')
        ->and($absent->json('error.code'))->toBe('not_found')
        ->and($refused->json('error'))->not->toBe($absent->json('error'))
        ->and($absent->json('error.fields'))->toBeNull();

    // Both are permanent under `ErrorCode::retryable()` -- 429 or >= 500 -- so a client outbox
    // drops both rather than retrying either for ever. Only one of them is explicable, which
    // is the entire distinction being bought.
    foreach ([$refused->status(), $absent->status()] as $status) {
        expect($status)->toBeGreaterThanOrEqual(400)
            ->and($status)->toBeLessThan(500)
            ->and($status)->not->toBe(429);
    }

    expect($refused->status())->toBe(422)->and($absent->status())->toBe(404);
});

it('keeps both settings admin-only whatever the request says, and refuses an unknown setting or a non-boolean value', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');
    ['token' => $stranger] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    // A member is refused with the one non-folded refusal groups already use: they hold the
    // roster and their own role, so nothing is concealed by saying why.
    gpSet($asha, $cid, 'members_can_send', false)
        ->assertStatus(422)
        ->assertJsonPath('error.fields.role', ['admin_required']);

    gpSet($stranger, $cid, 'members_can_send', false)->assertNotFound();
    gpSet($stranger, $cid, 'members_can_shout', false)->assertNotFound();

    // The same ordering inside the group: a member's malformed request is still
    // `admin_required`, never `setting: invalid`.
    gpSet($asha, $cid, 'members_can_shout', false)
        ->assertStatus(422)
        ->assertJsonPath('error.fields.role', ['admin_required']);

    /*
     * The setting name is resolved through a closed match over `SetGroupPermission::SETTINGS`,
     * which is why nothing a caller supplies is ever interpolated into SQL. Pinning the
     * constant here is what makes that argument checkable: a third name added to the list
     * without a matching column in `MembershipTransaction::allocate()` would be a 500, not a
     * write.
     */
    expect(SetGroupPermission::SETTINGS)->toBe(['members_can_send', 'members_can_edit_info']);

    gpSet($ravi, $cid, 'members_can_shout', false)
        ->assertStatus(422)
        ->assertJsonPath('error.fields.setting', ['invalid']);

    // The value is a BOOLEAN, and a string that reads like one is not one. A permission that
    // accepted `"false"` would be enabled by the truthiness rules of whichever language wrote
    // the client.
    foreach (['true', 'off', 0, 1, null, ['members_can_send']] as $value) {
        gpSet($ravi, $cid, 'members_can_send', $value)
            ->assertStatus(422)
            ->assertJsonPath('error.fields.value', ['invalid']);
    }

    // Nine refusals, nothing written: no flag moved, no `seq` consumed, no system message
    // minted.
    expect(groupState($cid))->toBe($before)
        ->and(gpFlags($cid))->toBe(['members_can_send' => true, 'members_can_edit_info' => false]);
});

it('opens title, avatar and description to members while edit-info is true and closes them again, opening nothing else in either state', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['token' => $bo, 'user' => $boUser] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    /*
     * The three operations NEITHER flag opens, in whichever state the flag happens to be.
     * Removal, roles and the settings themselves are admin-only "in all circumstances" --
     * members may not govern what members may do -- and asserting them only once, in one flag
     * state, would let an implementation that read the wrong column pass by luck.
     */
    $forbidden = function (string $why) use ($asha, $bo, $cid, $boUser): void {
        foreach ([
            fn () => test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/{$boUser->id}"),
            fn () => test()->withToken($asha)->putJson("/api/v1/conversations/{$cid}/participants/{$boUser->id}/role", ['role' => 'admin']),
            fn () => gpSet($asha, $cid, 'members_can_edit_info', false),
        ] as $attempt) {
            // PHPUnit's own assertion rather than `assertJsonPath`, for its third argument
            // alone: this closure runs three times in three flag states and a bare failure
            // would not say which one broke.
            test()->assertSame(
                ['admin_required'],
                $attempt()->assertStatus(422)->json('error.fields.role'),
                $why,
            );
        }

        // And the victim is still here, still a member: a refusal writes nothing.
        expect(DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $boUser->id])->first())
            ->left_at->toBeNull()
            ->role->toBe('member');

        // `$bo`'s own view is the second reader of the same fact: whatever the flag says, the
        // roster he can see never lost him.
        expect(conversationIn(delta($bo), $cid)['member_count'])->toBe(3);
    };

    $forbidden('while edit-info is closed');

    gpSet($ravi, $cid, 'members_can_edit_info', true)->assertNoContent();

    test()->withToken($asha)->putJson("/api/v1/conversations/{$cid}/title", ['title' => 'Thursday futsal'])
        ->assertNoContent();

    test()->withToken($asha)->putJson("/api/v1/conversations/{$cid}/description", ['description' => 'Pitch 2, 8pm sharp.'])
        ->assertNoContent();

    test()->withToken($asha)->putJson("/api/v1/conversations/{$cid}/avatar", ['avatar_url' => mintedAvatarUrl('futsal')])
        ->assertNoContent();

    $forbidden('while edit-info is open');

    expect(systemEvents($cid))->toBe([
        ['seq' => 1, 'k' => SystemEvent::GROUP_CREATED, 'a' => (int) $raviUser->id, 'v' => 'Sunday football'],
        ['seq' => 2, 'k' => SystemEvent::PERMISSIONS_CHANGED, 'a' => (int) $raviUser->id, 'v' => 'members_can_edit_info=on'],
        ['seq' => 3, 'k' => SystemEvent::TITLE_CHANGED, 'a' => (int) $ashaUser->id, 'v' => 'Thursday futsal'],
        ['seq' => 4, 'k' => SystemEvent::DESCRIPTION_CHANGED, 'a' => (int) $ashaUser->id],
        ['seq' => 5, 'k' => SystemEvent::AVATAR_CHANGED, 'a' => (int) $ashaUser->id],
    ]);

    gpSet($ravi, $cid, 'members_can_edit_info', false)->assertNoContent();

    $closed = groupState($cid);

    // Closed again, and the same member's next title change is the same `admin_required` it
    // would have been before the flag was ever opened.
    test()->withToken($asha)->putJson("/api/v1/conversations/{$cid}/title", ['title' => 'Sunday football'])
        ->assertStatus(422)
        ->assertJsonPath('error.fields.role', ['admin_required']);

    $forbidden('after edit-info closed again');

    expect(groupState($cid))->toBe($closed)
        ->and(DB::table('conversations')->where('id', $cid)->value('title'))->toBe('Thursday futsal');
});

it('meets the send gate at promotion time rather than at scheduling time, and the parked row goes terminal', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    $clientId = (string) Str::uuid();

    Scheduling::park($asha, $cid, 'queued before the shutters came down', Scheduling::at(3600), $clientId)
        ->assertStatus(202);

    gpSet($ravi, $cid, 'members_can_send', false)->assertNoContent();

    $closed = groupState($cid);

    Scheduling::makeDue();

    $written = gpLogDuring(fn () => Scheduling::promote());

    $parked = DB::table('scheduled_messages')->where('client_id', $clientId)->first();

    /*
     * The promoter calls INTO `SendMessage`, so the announcement conjunct is the same conjunct
     * an interactive send meets -- there is no second gate here to forget. The refusal is
     * `validation_failed`, which is not retryable, so the row is stamped terminal by the
     * guarded statement rather than left pending and due again in sixty seconds for ever.
     * `promoted_at` means "the promoter has finished with this row", not "a message exists",
     * and this is the case that distinction exists for.
     */
    expect(DB::table('messages')->where('client_id', $clientId)->count())->toBe(0)
        ->and($parked->promoted_at)->not->toBeNull()
        ->and($parked->canceled_at)->toBeNull()
        ->and($written)->toContain('sched.refused')
        ->and($written)->toContain('validation_failed');

    // The refusal consumed no allocation, exactly as the interactive one does not: same
    // statement, same zero rows, same rollback.
    expect(groupState($cid))->toBe($closed);

    /*
     * "Regardless of the permission state when it was scheduled" cuts both ways, and this is
     * the direction that is easy to get wrong by adding a helpful park-time check: a park into
     * an ALREADY-CLOSED group is still accepted, because `ScheduleMessage`'s only gate is
     * participation and the flag it would have to consult is one the group may well have
     * reopened by the time the message is due. The gate is met once, at promotion, by the
     * state that commits.
     */
    $whileClosed = (string) Str::uuid();

    Scheduling::park($asha, $cid, 'parked with the shutters already down', Scheduling::at(3600), $whileClosed)
        ->assertStatus(202);

    Scheduling::makeDue();
    Scheduling::promote();

    expect(DB::table('messages')->where('client_id', $whileClosed)->count())->toBe(0)
        ->and(DB::table('scheduled_messages')->where('client_id', $whileClosed)->value('promoted_at'))
        ->not->toBeNull();

    // And neither row is due again. A permanent refusal that stayed pending would be these
    // rows knocking on the closed door every minute until the group reopened.
    Scheduling::promote();

    expect(DB::table('messages')->where('conversation_id', $cid)->where('type', 'text')->count())->toBe(0)
        ->and(groupState($cid))->toBe($closed);
});

it('answers a retry of a pre-closure acceptance with the original acceptance', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    $clientId = (string) Str::uuid();

    $accepted = send($asha, $cid, 'the last word before the shutters', $clientId)->assertCreated()->json();

    gpSet($ravi, $cid, 'members_can_send', false)->assertNoContent();

    $closed = groupState($cid);

    /*
     * Deduplication answers from `messages` on `(sender_id, client_id)` BEFORE any transaction
     * is opened, so no gate is consulted at all -- which is the only defensible behaviour: the
     * message already exists, the sender's device is holding an unacknowledged row for it, and
     * answering 422 would strand a message that is visibly in the conversation as permanently
     * failed on the one device that sent it.
     *
     * 200 rather than 201 on the replay, with a body the controller guarantees byte-identical,
     * so a client that ignores the status is still correct.
     */
    $retry = send($asha, $cid, 'the last word before the shutters', $clientId);

    expect($retry->status())->toBe(200)
        ->and($retry->json('d'))->toBe($accepted['d'])
        ->and($retry->json())->toBe($accepted);

    // One message, and the retry moved nothing: no second row, no allocation, no chat-list
    // movement.
    expect(DB::table('messages')->where('client_id', $clientId)->count())->toBe(1)
        ->and(groupState($cid))->toBe($closed);

    // A DIFFERENT client id from the same member is the refusal, which is what makes the
    // exemption above a property of the retry rather than of the sender.
    send($asha, $cid, 'and one more thing', (string) Str::uuid())
        ->assertStatus(422)
        ->assertJsonPath('error.fields.conversation', ['admins_only']);

    expect(groupState($cid))->toBe($closed);
});
