<?php

declare(strict_types=1);

use App\Events\ReadUpdated;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;

function acfLastSeq(int $cid): int
{
    return (int) DB::table('conversations')->where('id', $cid)->value('last_seq');
}

it('tells the renaming member their own position, at the rename line, on their own channels only', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    signIn('asha@example.com', 'asha');
    $raviId = (int) $raviUser->id;

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    Event::fake([ReadUpdated::class]);

    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/title", ['title' => 'Renamed'])
        ->assertNoContent();

    $seq = acfLastSeq($cid);
    $row = DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $raviId])->first();

    // The rename line IS the newest message, and the credit put him on it.
    expect(systemEvents($cid)[count(systemEvents($cid)) - 1]['k'])->toBe('title_changed')
        ->and((int) $row->last_read_seq)->toBe($seq);

    Event::assertDispatchedTimes(ReadUpdated::class, 1);
    Event::assertDispatched(ReadUpdated::class, function (ReadUpdated $e) use ($cid, $raviId, $seq) {
        $channels = array_map(fn ($c) => (string) $c, $e->broadcastOn());
        sort($channels);
        $frame = $e->broadcastWith();

        return $e->conversationId === $cid
            && $e->userIds === [$raviId]
            && $channels === ['presence-user.'.$raviId, 'private-user.'.$raviId]
            && $frame['t'] === 'read.update'
            && array_keys($frame['d']) === ['user_id', 'seq', 'at']
            && $frame['d']['user_id'] === $raviId
            && $frame['d']['seq'] === $seq
            && (bool) preg_match('/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$/', (string) $frame['d']['at']);
    });
});

it('sends nothing when the actor was already at or past the line', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    // A redundant rename mints nothing and rolls back: no line, no credit.
    Event::fake([ReadUpdated::class]);

    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/title", ['title' => 'Sunday football'])
        ->assertNoContent();

    Event::assertNotDispatched(ReadUpdated::class);
});

it('sends nothing for an invite-link join, which declines the credit', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    signIn('asha@example.com', 'asha');
    ['token' => $joiner, 'user' => $joinerUser] = signIn('joiner@example.com', 'joiner_j');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $code = (string) test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/invite")->assertOk()->json('code');

    Event::fake([ReadUpdated::class]);

    test()->withToken($joiner)->postJson("/api/v1/invites/{$code}")->assertSuccessful();

    expect(DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $joinerUser->id])->value('left_at'))
        ->toBeNull();

    Event::assertNotDispatched(ReadUpdated::class);
});

it('sends nothing for a succession, which has no actor', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    signIn('asha@example.com', 'asha');
    signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    Event::fake([ReadUpdated::class]);

    // The sole admin leaves: `member_left` credits nobody (the leaver's row is already ended)
    // and the promotion that follows is the server's, not a user's.
    test()->withToken($ravi)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    expect(collect(systemEvents($cid))->pluck('k')->slice(-2)->values()->all())
        ->toBe(['member_left', 'member_promoted']);

    Event::assertNotDispatched(ReadUpdated::class);
});
