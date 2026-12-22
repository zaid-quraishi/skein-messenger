<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;
use Tests\Support\Scheduling;

function cancelScheduled(string $token, int $cid, string $clientId): void
{
    test()->withToken($token)
        ->deleteJson("/api/v1/conversations/{$cid}/scheduled/{$clientId}")
        ->assertNoContent();
}

/** @return list<string> */
function cancelListClientIds(string $token, int $cid): array
{
    return array_column(
        test()->withToken($token)->getJson("/api/v1/conversations/{$cid}/scheduled")->assertOk()->json('scheduled'),
        'client_id',
    );
}

it('answers 204 for a cancel however the row stands, and cancels only the sender own', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $me, 'cid' => $cid] = pair();

    $mine = (string) Str::uuid();
    Scheduling::park($ravi, $cid, 'cancel me', Scheduling::at(3600), $mine)->assertStatus(202);

    cancelScheduled($ravi, $cid, $mine);

    $first = DB::table('scheduled_messages')->where('client_id', $mine)->value('canceled_at');
    expect($first)->not->toBeNull();

    // Already cancelled, twice over: succeeds and retains the first value.
    cancelScheduled($ravi, $cid, $mine);
    cancelScheduled($ravi, $cid, $mine);

    expect(DB::table('scheduled_messages')->where('client_id', $mine)->value('canceled_at'))->toBe($first);

    // Never existed, and a malformed identifier: the same 204. The client does the same thing
    // in every case, so a code would distinguish states nothing acts on -- and an offline
    // `sched.cancel` draining hours late must not be reported as a failure for behaving
    // correctly.
    cancelScheduled($ravi, $cid, (string) Str::uuid());
    cancelScheduled($ravi, $cid, 'not-a-uuid');

    // Somebody else's client_id is a no-op that touches nothing, scoped by `sender_id = :me`
    // rather than by a check that could be forgotten.
    $hers = (string) Str::uuid();
    Scheduling::park($asha, $cid, 'hers', Scheduling::at(3600), $hers)->assertStatus(202);

    cancelScheduled($ravi, $cid, $hers);

    expect(DB::table('scheduled_messages')->where('client_id', $hers)->value('canceled_at'))->toBeNull();

    // And a cancel touches no message, no seq and no rev, because the message it names does
    // not exist.
    expect((int) DB::scalar('SELECT last_seq FROM conversations WHERE id = ?', [$cid]))->toBe(0)
        ->and((int) DB::scalar('SELECT last_rev FROM conversations WHERE id = ?', [$cid]))->toBe(0)
        ->and(DB::table('messages')->where('conversation_id', $cid)->count())->toBe(0)
        ->and(DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $me])
            ->value('last_read_seq'))->toBe(0);
});

it('lists only the caller pending rows, for one conversation', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    ['user' => $miraUser] = signIn('mira@example.com', 'mira');
    $other = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $miraUser->id])->json('conversation.id');

    $pending = (string) Str::uuid();
    $cancelled = (string) Str::uuid();
    $promoted = (string) Str::uuid();
    $elsewhere = (string) Str::uuid();

    Scheduling::park($ravi, $cid, 'still pending', Scheduling::at(7200), $pending)->assertStatus(202);
    Scheduling::park($ravi, $cid, 'to be cancelled', Scheduling::at(3600), $cancelled)->assertStatus(202);
    Scheduling::park($ravi, $cid, 'to be promoted', Scheduling::at(1800), $promoted)->assertStatus(202);
    Scheduling::park($ravi, $other, 'another conversation', Scheduling::at(3600), $elsewhere)->assertStatus(202);

    // Ordered by `(scheduled_at, id)`, so the soonest is first.
    expect(cancelListClientIds($ravi, $cid))->toBe([$promoted, $cancelled, $pending]);

    cancelScheduled($ravi, $cid, $cancelled);

    // Promote just the one, by making only it due.
    DB::update(
        "UPDATE scheduled_messages SET scheduled_at = now() - interval '1 second' WHERE client_id = CAST(? AS uuid)",
        [$promoted],
    );
    Scheduling::promote();

    // A cancelled row and a promoted row both leave the pending list -- the two absences the
    // partial index is built on.
    expect(cancelListClientIds($ravi, $cid))->toBe([$pending])
        ->and(cancelListClientIds($ravi, $other))->toBe([$elsewhere])
        // The rows are KEPT, so "why did my scheduled message never arrive" has an answer and
        // `promoted_at` + `client_id` audits the promoter.
        ->and(DB::table('scheduled_messages')->count())->toBe(4);
});
