<?php

declare(strict_types=1);

use App\Events\ConversationChanged;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;

/**
 * @return array{ravi: string, asha: string, bo: string, ravi_id: int, asha_id: int, bo_id: int, group: int}
 */
function ccfWorld(): array
{
    ['token' => $ravi, 'user' => $r] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $a] = signIn('asha@example.com', 'asha');
    ['token' => $bo, 'user' => $b] = signIn('bo@example.com', 'bo_carter');

    $group = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    return [
        'ravi' => $ravi, 'asha' => $asha, 'bo' => $bo,
        'ravi_id' => (int) $r->id, 'asha_id' => (int) $a->id, 'bo_id' => (int) $b->id,
        'group' => $group,
    ];
}

/**
 * A DM from ravi to somebody he shares no group with, so it is a message request on their
 * side: the only kind of row `accept` changes.
 *
 * @return array{cid: int, token: string, id: int}
 */
function ccfRequest(array $w): array
{
    ['token' => $token, 'user' => $user] = signIn('cc-stranger@example.com', 'cc_stranger');

    $cid = (int) test()->withToken($w['ravi'])
        ->postJson('/api/v1/conversations', ['peer_user_id' => $user->id])
        ->assertOk()->json('conversation.id');

    expect(DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $user->id])->value('accepted_at'))
        ->toBeNull();

    return ['cid' => $cid, 'token' => $token, 'id' => (int) $user->id];
}

/** @return list<int> */
function ccfSorted(array $ids): array
{
    sort($ids);

    return array_values($ids);
}

/**
 * Runs one dispatch site. Setup happens before `Event::fake`, so only the action under test is
 * observed.
 *
 * @return array{0: int, 1: list<int>} the conversation and the expected audience
 */
function ccfSite(string $site, array $w): array
{
    $g = $w['group'];
    $all = [$w['ravi_id'], $w['asha_id'], $w['bo_id']];

    $act = match ($site) {
        'pinned' => fn () => test()->withToken($w['asha'])->putJson("/api/v1/conversations/{$g}/pinned", ['pinned' => true]),
        'muted' => fn () => test()->withToken($w['asha'])->putJson("/api/v1/conversations/{$g}/muted", ['muted_until' => '2099-01-01T00:00:00.000Z']),
        'archived' => fn () => test()->withToken($w['asha'])->putJson("/api/v1/conversations/{$g}/archived", ['archived' => true]),
        'folder' => (function () use ($w, $g) {
            $folder = (int) test()->withToken($w['asha'])->postJson('/api/v1/folders', ['name' => 'Work'])->assertCreated()->json('id');

            return fn () => test()->withToken($w['asha'])->putJson("/api/v1/conversations/{$g}/folder", ['folder_id' => $folder]);
        })(),
        'accept' => null,
        'unread' => fn () => test()->withToken($w['asha'])->postJson("/api/v1/conversations/{$g}/unread"),
        'read clears the mark' => (function () use ($w, $g) {
            test()->withToken($w['asha'])->postJson("/api/v1/conversations/{$g}/unread")->assertNoContent();
            $seq = (int) DB::table('conversations')->where('id', $g)->value('last_seq');

            return fn () => test()->withToken($w['asha'])->postJson("/api/v1/conversations/{$g}/read", ['d' => ['seq' => $seq]]);
        })(),
        'title' => fn () => test()->withToken($w['ravi'])->putJson("/api/v1/conversations/{$g}/title", ['title' => 'Renamed']),
        'avatar' => fn () => test()->withToken($w['ravi'])->putJson("/api/v1/conversations/{$g}/avatar", ['avatar_url' => mintedAvatarUrl('g')]),
        'permission' => fn () => test()->withToken($w['ravi'])->putJson("/api/v1/conversations/{$g}/permissions", ['setting' => 'members_can_send', 'value' => false]),
        'timer' => fn () => test()->withToken($w['ravi'])->putJson("/api/v1/conversations/{$g}/disappear", ['seconds' => 86400]),
    };

    if ($site === 'accept') {
        $request = ccfRequest($w);

        Event::fake([ConversationChanged::class]);
        acceptConversation($request['token'], $request['cid'])->assertNoContent();

        // Both sides: the accepter's other devices, and the requester, whose "they have not
        // accepted yet" line must go.
        return [$request['cid'], ccfSorted([$w['ravi_id'], $request['id']])];
    }

    Event::fake([ConversationChanged::class]);
    $act()->assertSuccessful();

    $own = in_array($site, ['pinned', 'muted', 'archived', 'folder', 'unread', 'read clears the mark'], true);

    return [$g, $own ? [$w['asha_id']] : ccfSorted($all)];
}

it('sends one content-free conv.changed to the right audience', function (string $site) {
    $w = ccfWorld();

    [$cid, $audience] = ccfSite($site, $w);

    Event::assertDispatchedTimes(ConversationChanged::class, 1);

    Event::assertDispatched(ConversationChanged::class, function (ConversationChanged $e) use ($cid, $audience) {
        $channels = array_map(fn ($c) => (string) $c, $e->broadcastOn());
        sort($channels);
        $expected = array_merge(
            array_map(fn (int $id) => 'presence-user.'.$id, $audience),
            array_map(fn (int $id) => 'private-user.'.$id, $audience),
        );
        sort($expected);

        expect($e->conversationId)->toBe($cid)
            ->and(ccfSorted($e->userIds))->toBe($audience)
            ->and($channels)->toBe($expected)
            ->and($e->broadcastAs())->toBe('conv.changed')
            ->and($e->queue)->toBe('fanout')
            // Byte for byte. `"d":[]` is what the obvious implementation produces, and both
            // clients discard it.
            ->and(json_encode($e->broadcastWith()))
            ->toBe('{"v":1,"t":"conv.changed","cid":"'.$cid.'","d":{}}');

        return true;
    });
})->with([
    'pinned', 'muted', 'archived', 'folder', 'accept', 'unread', 'read clears the mark',
    'title', 'avatar', 'permission', 'timer',
]);

it('sends nothing when nothing changed: a repeat accept, a redundant rename, a redundant timer', function () {
    $w = ccfWorld();
    $g = $w['group'];
    $request = ccfRequest($w);

    acceptConversation($request['token'], $request['cid'])->assertNoContent();
    test()->withToken($w['ravi'])->putJson("/api/v1/conversations/{$g}/disappear", ['seconds' => 86400])->assertNoContent();

    Event::fake([ConversationChanged::class]);

    // Idempotent by its WHERE clause: nothing accepted, nothing to announce.
    acceptConversation($request['token'], $request['cid'])->assertNoContent();

    // A rename to the title it already has is a MembershipUnchanged rollback: the membership
    // transaction rolls back, and so does anything it dispatched.
    test()->withToken($w['ravi'])->putJson("/api/v1/conversations/{$g}/title", ['title' => 'Sunday football'])
        ->assertNoContent();

    // The timer it already holds allocates nothing.
    test()->withToken($w['ravi'])->putJson("/api/v1/conversations/{$g}/disappear", ['seconds' => 86400])->assertNoContent();

    Event::assertNotDispatched(ConversationChanged::class);
});

it('sends nothing from a refused membership transaction', function () {
    $w = ccfWorld();
    $g = $w['group'];

    // Members may not change the permission settings; the transaction refuses and rolls back.
    Event::fake([ConversationChanged::class]);

    test()->withToken($w['asha'])->putJson("/api/v1/conversations/{$g}/permissions", ['setting' => 'members_can_send', 'value' => false])
        ->assertStatus(422)->assertJsonPath('error.fields.role', ['admin_required']);

    Event::assertNotDispatched(ConversationChanged::class);
});

it('is never sent from a transaction that rolls back', function () {
    $w = ccfWorld();

    Event::fake([ConversationChanged::class]);

    // The event's own after-commit property, asserted directly rather than through a code path
    // that happens to throw before its dispatch line.
    try {
        DB::transaction(function () use ($w) {
            ConversationChanged::dispatch($w['group'], [$w['ravi_id']]);

            throw new RuntimeException('roll back');
        });
    } catch (RuntimeException) {
    }

    Event::assertNotDispatched(ConversationChanged::class);

    DB::transaction(fn () => ConversationChanged::dispatch($w['group'], [$w['ravi_id']]));

    Event::assertDispatchedTimes(ConversationChanged::class, 1);
});
