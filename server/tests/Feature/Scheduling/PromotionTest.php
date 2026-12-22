<?php

declare(strict_types=1);

use App\Jobs\FanOutMessage;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;
use Illuminate\Support\Str;
use Tests\Support\Scheduling;
use Tests\Support\Sweeps;

/** The structured log written while `$work` ran. */
function promotionLogDuring(callable $work): string
{
    return Sweeps::logDuring($work);
}

/** @return array<string, mixed> */
function promotionConversation(int $cid): array
{
    return (array) DB::table('conversations')->where('id', $cid)
        ->select('last_seq', 'last_rev', 'last_message_at', 'last_message_preview', 'last_message_sender_id')
        ->first();
}

it('allocates a fresh seq at promotion, above every message parked before it', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'cid' => $cid] = pair();

    $clientId = (string) Str::uuid();

    Scheduling::park($ravi, $cid, 'promoted body', Scheduling::at(3600), $clientId)->assertStatus(202);

    // Two ordinary sends AFTER the park: the promoted message must sort above both, which is
    // what makes "fresh allocation at promotion" falsifiable.
    $firstSeq = (int) send($ravi, $cid, 'one')->assertCreated()->json('d.seq');
    $secondSeq = (int) send($ravi, $cid, 'two')->assertCreated()->json('d.seq');

    $before = promotionConversation($cid);

    Scheduling::makeDue();
    Scheduling::promote();

    $message = DB::table('messages')->where('client_id', $clientId)->first();
    $after = promotionConversation($cid);

    expect(DB::table('messages')->where('client_id', $clientId)->count())->toBe(1)
        ->and((int) $message->seq)->toBe((int) $after['last_seq'])
        ->and((int) $message->seq)->toBeGreaterThan($secondSeq)
        ->and((int) $message->seq)->toBeGreaterThan($firstSeq)
        // Both counters advanced by exactly one, in the send's own transaction.
        ->and((int) $after['last_seq'] - (int) $before['last_seq'])->toBe(1)
        ->and((int) $after['last_rev'] - (int) $before['last_rev'])->toBe(1)
        // And the three denormalised chat-list fields describe it.
        ->and($after['last_message_preview'])->toBe('promoted body')
        ->and((int) $after['last_message_sender_id'])->toBe($me)
        ->and($after['last_message_at'])->toBe($message->created_at);

    // `created_at` is the instant of PROMOTION, not of parking.
    $parkedAt = DB::table('scheduled_messages')->where('client_id', $clientId)->value('created_at');

    expect($message->created_at)->toBeGreaterThan($parkedAt);

    // The sender's own watermark advanced exactly as on a send, so the promoted message does
    // not count as unread to its own sender.
    expect((int) DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $me])
        ->value('last_read_seq'))->toBe((int) $message->seq);

    expect(DB::table('scheduled_messages')->where('client_id', $clientId)->value('promoted_at'))
        ->not->toBeNull();
});

it('produces a wire row indistinguishable from a hand-sent message', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $scheduled = (string) Str::uuid();

    Scheduling::park($ravi, $cid, 'from the promoter', Scheduling::at(3600), $scheduled)->assertStatus(202);
    send($ravi, $cid, 'by hand')->assertCreated();

    Scheduling::makeDue();
    Scheduling::promote();

    $rows = batchFor(sync($ravi, [$cid => 0]), $cid)['messages'];
    $byBody = array_column($rows, null, 'body');

    $promoted = $byBody['from the promoter'];
    $handSent = $byBody['by hand'];

    expect(array_keys($promoted))->toBe(array_keys($handSent));

    foreach (array_keys($promoted) as $key) {
        expect($key)->not->toContain('sched');
    }

    expect(json_encode($promoted, JSON_THROW_ON_ERROR))->not->toContain('scheduled');
});

it('clears the scheduling user draft, because a promotion is a send', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'asha' => $asha, 'asha_id' => $her, 'cid' => $cid] = pair();

    /*
     * `SendMessage` step 3b empties the sender's composer inside the send transaction, and the
     * promoter is a caller of `SendMessage` -- so the clear runs on the promoter's cycle, for
     * the user who scheduled the message, with no keystroke of theirs anywhere in the sequence.
     */
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/draft", [
        'draft' => 'the rest of what I was going to say',
        'updated_at' => '2026-09-04T09:30:15.250Z',
    ])->assertOk()->assertJsonPath('stored', true);

    test()->withToken($asha)->putJson("/api/v1/conversations/{$cid}/draft", [
        'draft' => 'her own half sentence',
        'updated_at' => '2026-09-04T09:30:15.250Z',
    ])->assertOk()->assertJsonPath('stored', true);

    Scheduling::park($ravi, $cid, 'said on a timer', Scheduling::at(3600), (string) Str::uuid())->assertStatus(202);

    Scheduling::makeDue();
    Scheduling::promote();

    $mine = DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $me])->first();

    expect($mine->draft)->toBeNull()
        // Stamped, not merely emptied: the stamp is what refuses a draft PUT still in flight
        // when the promoter fired, and `draft_cleared_at` beside it is what refuses the same
        // PUT from a device whose clock runs ahead of this server.
        ->and($mine->draft_updated_at)->not->toBeNull()
        ->and($mine->draft_cleared_at)->not->toBeNull()
        // And the recipient's composer is untouched, as on any other send.
        ->and(DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $her])->value('draft'))
        ->toBe('her own half sentence');
});

it('is a provable no-op when re-run over rows it has already finished with', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $clientId = (string) Str::uuid();

    Scheduling::park($ravi, $cid, 'once and once only', Scheduling::at(3600), $clientId)->assertStatus(202);

    Scheduling::makeDue();
    Scheduling::promote();

    $after = promotionConversation($cid);
    $promotedAt = DB::table('scheduled_messages')->where('client_id', $clientId)->value('promoted_at');

    // By hand, exactly as an operator would. `client_id` idempotency is what makes this
    // provable rather than an argument.
    Scheduling::promote();
    Scheduling::promote();
    Scheduling::promote();

    expect(DB::table('messages')->where('client_id', $clientId)->count())->toBe(1)
        ->and(promotionConversation($cid))->toBe($after)
        ->and(DB::table('scheduled_messages')->where('client_id', $clientId)->value('promoted_at'))
        ->toBe($promotedAt);
});

it('marks a permanently refused promotion terminal and never retries it', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');
    signIn('mira@example.com', 'mira');

    $cid = (int) createGroup($ravi, ['asha', 'mira'])->assertCreated()->json('conversation.id');

    $clientId = (string) Str::uuid();

    Scheduling::park($asha, $cid, 'sent from a group I later left', Scheduling::at(3600), $clientId)->assertStatus(202);

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertSuccessful();

    $before = promotionConversation($cid);

    Scheduling::makeDue();

    $written = promotionLogDuring(fn () => Scheduling::promote());

    // No message, and the row is terminal rather than due again in sixty seconds for ever --
    // `promoted_at` means "the promoter has finished with this row", not "a message exists".
    expect(DB::table('messages')->where('client_id', $clientId)->count())->toBe(0)
        ->and(DB::table('scheduled_messages')->where('client_id', $clientId)->value('promoted_at'))
        ->not->toBeNull()
        ->and($written)->toContain('sched.refused')
        ->and($written)->toContain('not_found');

    // The refusal consumed no allocation.
    expect(promotionConversation($cid))->toBe($before);

    // And the next tick does nothing at all with it.
    Scheduling::promote();

    expect(DB::table('messages')->where('client_id', $clientId)->count())->toBe(0)
        ->and(promotionConversation($cid))->toBe($before);
});

it('refuses to promote a scheduled message whose sender is now deleted', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $clientId = (string) Str::uuid();

    Scheduling::park($asha, $cid, 'from an account deleted before this tick', Scheduling::at(3600), $clientId)
        ->assertStatus(202);

    // Bypasses `DeleteAccount::handle()` entirely on purpose: this proves `SendMessage`'s OWN
    // check, not that the deletion's sweep ran in time -- that ordering race is the whole
    // reason the check has to live here rather than only at deletion time (see the SQL's own
    // comment).
    DB::update(
        'UPDATE users SET deleted_at = now() WHERE id = (SELECT id FROM users WHERE username = ?)',
        ['asha'],
    );

    $before = promotionConversation($cid);

    Scheduling::makeDue();

    $written = promotionLogDuring(fn () => Scheduling::promote());

    expect(DB::table('messages')->where('client_id', $clientId)->count())->toBe(0)
        ->and(DB::table('scheduled_messages')->where('client_id', $clientId)->value('promoted_at'))
        ->not->toBeNull()
        ->and($written)->toContain('sched.refused')
        ->and($written)->toContain('not_found');

    expect(promotionConversation($cid))->toBe($before);
});

it('leaves an ordinary send byte-identical whether scheduled_at is absent or null', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    Queue::fake([FanOutMessage::class]);

    $absent = send($ravi, $cid, 'no mention of the parameter')->assertCreated()->json();

    $explicitNull = test()->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/messages", [
        'v' => 1,
        't' => 'msg.send',
        'client_id' => (string) Str::uuid(),
        'cid' => (string) $cid,
        'd' => ['type' => 'text', 'body' => 'the parameter, as null', 'scheduled_at' => null],
    ])->assertCreated()->json();

    // The ack's shape is the ack's shape: six keys, in the same order, and no seventh for a
    // parameter that was never a field on a message.
    expect(array_keys($explicitNull['d']))->toBe(array_keys($absent['d']))
        ->and(array_keys($absent['d']))
        ->toBe(['client_id', 'message_id', 'seq', 'rev', 'created_at', 'album_id'])
        // Consecutive allocation on both, from the same counter.
        ->and((int) $explicitNull['d']['seq'])->toBe((int) $absent['d']['seq'] + 1)
        ->and((int) $explicitNull['d']['rev'])->toBe((int) $absent['d']['rev'] + 1);

    // Both fanned out, exactly as before the parameter existed.
    Queue::assertPushed(FanOutMessage::class, 2);

    expect(DB::table('scheduled_messages')->count())->toBe(0)
        ->and(promotionConversation($cid)['last_message_preview'])->toBe('the parameter, as null');
});

it('discards scheduled_at on an edit and creates no scheduled row', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $messageId = (int) send($ravi, $cid, 'original')->assertCreated()->json('d.message_id');

    $before = (array) DB::table('messages')->where('id', $messageId)->first();

    test()->withToken($ravi)->patchJson("/api/v1/messages/{$messageId}", [
        'body' => 'edited',
        'scheduled_at' => Scheduling::at(3600),
    ])->assertOk();

    $after = (array) DB::table('messages')->where('id', $messageId)->first();

    expect(DB::table('scheduled_messages')->count())->toBe(0)
        ->and($after['body'])->toBe('edited')
        ->and($after['seq'])->toBe($before['seq'])
        ->and($after['created_at'])->toBe($before['created_at']);
});
