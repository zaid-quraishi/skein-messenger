<?php

declare(strict_types=1);

use App\Actions\Conversations\AddMember;
use App\Actions\Conversations\LeaveGroup;
use App\Actions\Conversations\RemoveMember;
use App\Exceptions\ApiException;
use App\Models\User;
use App\Support\ConversationGate;
use Illuminate\Support\Facades\DB;

it('refuses a removal by an admin whose own demotion committed while it was in flight', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');
    $victim = User::factory()->create();

    $cid = (int) createGroup($ravi, ['asha', $victim->username])->assertStatus(201)->json('conversation.id');

    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}/role", ['role' => 'admin'])
        ->assertNoContent();

    // The gate says yes. This is the value a request would have read on its way in, and it is
    // already stale by the time the transaction opens.
    app(ConversationGate::class)->group((int) $raviUser->id, $cid, requireAdmin: true);

    // Asha's demotion of Ravi commits in between.
    DB::update(
        "UPDATE participants SET role = 'member', updated_at = now() WHERE conversation_id = ? AND user_id = ?",
        [$cid, $raviUser->id],
    );

    $before = groupState($cid);

    expect(fn () => app(RemoveMember::class)->handle($cid, (int) $raviUser->id, (int) $victim->id))
        ->toThrow(fn (ApiException $e) => expect($e->fields)->toBe(ConversationGate::ADMIN_REQUIRED));

    expect(groupState($cid))->toBe($before);
});

it('resolves two admins removing each other to exactly one removal', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}/role", ['role' => 'admin'])
        ->assertNoContent();

    // Both were admins when they decided.
    app(RemoveMember::class)->handle($cid, (int) $raviUser->id, (int) $ashaUser->id);

    $before = groupState($cid);

    expect(fn () => app(RemoveMember::class)->handle($cid, (int) $ashaUser->id, (int) $raviUser->id))
        ->toThrow(fn (ApiException $e) => expect($e->errorCode->value)->toBe('not_found'));

    expect(groupState($cid))->toBe($before)
        ->and(collect(systemEvents($cid))->where('k', 'member_removed'))->toHaveCount(1)
        ->and(DB::table('participants')->where('conversation_id', $cid)->whereNull('left_at')->where('role', 'admin')->count())
        ->toBeGreaterThanOrEqual(1);
});

it('commits an add racing a leave as one of the two sequential outcomes, never a mixture', function (string $order) {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    // Asha leaves and is added back, or is added back after leaving -- the two serialisations
    // of one race. Both are legal; a mixture is not.
    if ($order === 'left then added') {
        app(LeaveGroup::class)->handle($cid, (int) $ashaUser->id);
        app(AddMember::class)->handle($cid, (int) $raviUser->id, 'asha');
    } else {
        app(AddMember::class)->handle($cid, (int) $raviUser->id, 'asha');
        app(LeaveGroup::class)->handle($cid, (int) $ashaUser->id);
    }

    $rows = DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaUser->id)->get();
    $kinds = collect(systemEvents($cid))->pluck('k')->all();

    // Exactly one participant record whichever way it went.
    expect($rows)->toHaveCount(1);

    if ($order === 'left then added') {
        // Left, then added: she is present, and the events say so in seq order.
        expect($rows[0]->left_at)->toBeNull()
            ->and($kinds)->toBe(['group_created', 'member_left', 'member_added']);
    } else {
        // Added first -- a no-op, because she was still a current participant, so it mints
        // nothing -- then left.
        expect($rows[0]->left_at)->not->toBeNull()
            ->and($kinds)->toBe(['group_created', 'member_left']);
    }
})->with(['left then added', 'added then left']);

it('never decides from a role the client supplied or a value read earlier', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $before = groupState($cid);

    // A body field named `role` is the role to SET, never the role the requester claims to
    // hold; there is no input anywhere that a client could use to assert its own authority.
    test()->withToken($asha)->putJson("/api/v1/conversations/{$cid}/title", [
        'title' => 'Hijacked',
        'role' => 'admin',
    ])->assertStatus(422)->assertJsonPath('error.fields.role', ['admin_required']);

    // And a departed participant's earlier membership buys nothing later.
    app(LeaveGroup::class)->handle($cid, (int) $ashaUser->id);

    $afterLeaving = groupState($cid);

    expect(fn () => app(AddMember::class)->handle($cid, (int) $ashaUser->id, 'ravi_k'))
        ->toThrow(fn (ApiException $e) => expect($e->errorCode->value)->toBe('not_found'));

    expect(groupState($cid))->toBe($afterLeaving)
        ->and($before['conversation']['last_seq'])->toBe(1)
        ->and($raviUser->id)->toBeGreaterThan(0);
});
