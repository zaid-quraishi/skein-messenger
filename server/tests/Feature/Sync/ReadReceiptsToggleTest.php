<?php

declare(strict_types=1);

use App\Events\DeliveredUpdated;
use App\Events\ReadUpdated;
use App\Events\TicksUpdated;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;
use Illuminate\Testing\TestResponse;

/*
 * Read receipts are a disclosure both parties consent to
 *
 * One boolean on `users`, on by default, and three independent serve-time withholding points
 * that must agree. The file is organised around the fact that they are independent: each is
 * reachable without the other two, so a regression in any one of them would leak read state
 * past a setting the other two still honour, and no test that exercised only its neighbour
 * would notice.
 */

/** `GET /me/read-receipts` -> `{enabled}`. */
function rrtGet(string $token): TestResponse
{
    return test()->withToken($token)->getJson('/api/v1/me/read-receipts');
}

/** `PUT /me/read-receipts` -> `{enabled}`, answering the stored value. */
function rrtSet(string $token, bool $enabled): TestResponse
{
    return test()->withToken($token)->putJson('/api/v1/me/read-receipts', ['enabled' => $enabled]);
}

/** `POST /conversations/{id}/read` -- the only way a read watermark moves forward. */
function rrtRead(string $token, int $cid, int $seq): TestResponse
{
    return test()->withToken($token)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => $seq]]);
}

/**
 * One participant entry out of a serialised conversation, by user id rather than by position:
 * a DM's two rows are ordered by `user_id`, so a positional assertion would silently swap
 * which side it was pinning when the fixture's ids happened to land the other way round.
 *
 * @param  array<string, mixed>|null  $conversation
 * @return array<string, mixed>
 */
function rrtEntry(?array $conversation, int $userId): array
{
    expect($conversation)->not->toBeNull('the conversation was absent from the delta, so this asserted nothing');

    foreach ($conversation['participants'] as $entry) {
        if ((int) $entry['user_id'] === $userId) {
            return $entry;
        }
    }

    throw new RuntimeException("user {$userId} has no participant entry in conversation {$conversation['id']}");
}

/**
 * `GET /messages/{id}/receipts`, keyed by user id -- `receiptsByUser()`'s twin under this
 * file's own prefix, for the collision reason the header states.
 *
 * @return array<int, array<string, mixed>>
 */
function rrtReceipts(string $token, int $messageId): array
{
    $rows = test()->withToken($token)->getJson("/api/v1/messages/{$messageId}/receipts")
        ->assertOk()->json('recipients');

    return array_column($rows, null, 'user_id');
}

/**
 * The raw `users.updated_at`, read straight from the column.
 *
 * Never `$user->fresh()->updated_at`: an Eloquent cast normalises the value and would compare
 * two `Carbon` instances that agree to the second, while the whole question here is whether
 * the UPDATE statement touched the column at all. The string Postgres stores answers that
 * exactly.
 */
function rrtUpdatedAt(int $userId): string
{
    return (string) DB::scalar('SELECT updated_at FROM users WHERE id = ?', [$userId]);
}

/**
 * Push every `users` row an hour into the past.
 *
 * Load-bearing, not tidying. `RefreshDatabase` runs a test inside ONE transaction and `now()`
 * is the TRANSACTION timestamp, so a `SET updated_at = now()` that this file is trying to
 * catch would write back the very value it is being compared against -- the assertion would
 * pass against the bug. Ageing the prior state first is what makes "unchanged" falsifiable; it
 * is `agePriorState()`'s argument, narrowed to the one table in question.
 */
function rrtAgeUsers(): void
{
    DB::update("UPDATE users SET updated_at = now() - interval '1 hour'");
}

it('serves the toggle on by default, flips it both ways, and never bumps users.updated_at', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    $raviId = (int) $raviUser->id;

    // On by default -- the column's `DEFAULT true`, observed through the route rather than the
    // schema, because the route is what a fresh client asks.
    rrtGet($ravi)->assertOk()->assertExactJson(['enabled' => true]);

    rrtAgeUsers();
    $before = rrtUpdatedAt($raviId);

    rrtSet($ravi, false)->assertOk()->assertExactJson(['enabled' => false]);

    // Property 4. The stored value moved and the record's clock did not: a private setting
    // that advanced `updated_at` would page the user row into every correspondent's delta the
    // moment it changed, which is a disclosure of the act of hiding.
    expect((bool) DB::scalar('SELECT read_receipts FROM users WHERE id = ?', [$raviId]))->toBeFalse()
        ->and(rrtUpdatedAt($raviId))->toBe($before);

    rrtGet($ravi)->assertOk()->assertExactJson(['enabled' => false]);

    // And back on, because this is a preference rather than a one-way door -- with the clock
    // still untouched, so neither edge of the flip announces it.
    rrtSet($ravi, true)->assertOk()->assertExactJson(['enabled' => true]);

    expect(rrtGet($ravi)->assertOk()->json('enabled'))->toBeTrue()
        ->and(rrtUpdatedAt($raviId))->toBe($before);

    // The field is required rather than defaulted: a body that names nothing must not be read
    // as "off", since the failure mode of guessing is disclosing read state the user asked to
    // withhold.
    test()->withToken($ravi)->putJson('/api/v1/me/read-receipts', [])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.enabled.0', fn (string $m) => $m !== '');
});

it('addresses a withheld read update to the actor alone in both directions, while delivered still reaches both', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    // Seqs 1-2 from ravi, seq 3 from asha. The send transaction advances the SENDER's own
    // watermarks to the seq it wrote, so after this asha stands at 3 and ravi at 2 -- which is
    // what leaves each side a real forward advance to make below. Without that asymmetry both
    // reads would be no-ops and the audience assertions would be vacuous.
    send($ravi, $cid, 'm1')->assertStatus(201);
    send($ravi, $cid, 'm2')->assertStatus(201);
    send($asha, $cid, 'm3')->assertStatus(201);

    // ASHA turns it off, and RAVI is the one who reads: the predicate is `bool_and` over both
    // parties, so the withholding must bite on the advance of the user who changed nothing.
    rrtSet($asha, false)->assertOk();

    Event::fake([ReadUpdated::class, DeliveredUpdated::class]);

    rrtRead($ravi, $cid, 3)->assertNoContent();

    Event::assertDispatched(ReadUpdated::class, function (ReadUpdated $event) use ($cid, $raviId) {
        // Exactly `[$raviId]`, asserted as a literal rather than by absence of the peer: this
        // list is built in `AdvanceRead` as a one-element array, so an implementation that
        // appended the peer "for the client to filter" is a leak on the wire and fails here.
        expect($event->userIds)->toBe([$raviId])
            ->and($event->conversationId)->toBe($cid)
            ->and($event->payload['user_id'])->toBe($raviId)
            ->and($event->payload['seq'])->toBe(3)
            // Both channel names -- `private-` is what every client still subscribes to,
            // `presence-` is what carries `channel_data` once a client subscribes under that
            // name instead. See `ReadUpdated::broadcastOn()`.
            ->and(array_map(fn ($c) => (string) $c, $event->broadcastOn()))->toEqualCanonicalizing([
                'private-user.'.$raviId,
                'presence-user.'.$raviId,
            ]);

        return true;
    });

    // Property 2 at point (a). The same advance raised ravi's delivered watermark 2 -> 3, and
    // THAT frame is addressed to both parties as always.
    Event::assertDispatched(DeliveredUpdated::class, function (DeliveredUpdated $event) use ($raviId, $ashaId) {
        expect($event->userIds)->toEqualCanonicalizing([$raviId, $ashaId])
            ->and($event->payload['user_id'])->toBe($raviId)
            ->and($event->payload['seq'])->toBe(3);

        return true;
    });

    // Now the other direction, with the SAME flag still off: asha, who turned it off, is
    // withheld from ravi too. Reciprocity is not a second setting.
    send($ravi, $cid, 'm4')->assertStatus(201);

    Event::fake([ReadUpdated::class, DeliveredUpdated::class]);

    rrtRead($asha, $cid, 4)->assertNoContent();

    Event::assertDispatched(ReadUpdated::class, fn (ReadUpdated $e) => $e->userIds === [$ashaId]
        && $e->payload['user_id'] === $ashaId
        && $e->payload['seq'] === 4);

    Event::assertDispatched(DeliveredUpdated::class, function (DeliveredUpdated $event) use ($raviId, $ashaId) {
        expect($event->userIds)->toEqualCanonicalizing([$raviId, $ashaId]);

        return true;
    });
});

it('masks the peer read watermark in both deltas, leaves delivered and the own row honest, and restores on the next serve', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    send($ravi, $cid, 'm1')->assertStatus(201);
    send($ravi, $cid, 'm2')->assertStatus(201);
    send($ravi, $cid, 'm3')->assertStatus(201);

    // Deliberately DIFFERENT watermarks: ravi at 3 by construction, asha at 2. Two distinct
    // non-zero values mean "masked to 0" cannot be confused with "happened to equal the other
    // side".
    rrtRead($asha, $cid, 2)->assertNoContent();

    $honest = conversationIn(delta($ravi), $cid);

    expect(rrtEntry($honest, $ashaId)['last_read_seq'])->toBe(2)
        ->and(rrtEntry($honest, $ashaId)['last_read_at'])->not->toBeNull()
        ->and($honest['min_read_seq'])->toBe(2);

    rrtSet($asha, false)->assertOk();

    // -- ravi's view: his peer's read state is gone, his own is untouched -----
    $raviView = conversationIn(delta($ravi), $cid);
    $peer = rrtEntry($raviView, $ashaId);
    $own = rrtEntry($raviView, $raviId);

    expect($peer['last_read_seq'])->toBe(0)
        ->and($peer['last_read_at'])->toBeNull()
        // Property 2 at point (b): the delivered pair on the SAME masked row is served exactly
        // as stored. A mask that took the row rather than the two read fields would lose the
        // peer's single tick as well.
        ->and($peer['last_delivered_seq'])->toBe(2)
        ->and($peer['last_delivered_at'])->not->toBeNull()
        // The requester's own state is his own -- never masked, whoever's flag caused the
        // withholding.
        ->and($own['last_read_seq'])->toBe(3)
        ->and($own['last_read_at'])->not->toBeNull()
        // The aggregate follows the rows. Serving `min_read_seq` honestly while blanking the
        // row it is a minimum over would hand the client back the very number the row just
        // withheld.
        ->and($raviView['min_read_seq'])->toBe(0)
        ->and($raviView['min_delivered_seq'])->toBe(2);

    // -- asha's view: RECIPROCITY. She turned it off, so she stops receiving --
    $ashaView = conversationIn(delta($asha), $cid);

    expect(rrtEntry($ashaView, $raviId)['last_read_seq'])->toBe(0)
        ->and(rrtEntry($ashaView, $raviId)['last_read_at'])->toBeNull()
        ->and(rrtEntry($ashaView, $raviId)['last_delivered_seq'])->toBe(3)
        ->and(rrtEntry($ashaView, $ashaId)['last_read_seq'])->toBe(2)
        ->and(rrtEntry($ashaView, $ashaId)['last_read_at'])->not->toBeNull()
        ->and($ashaView['min_read_seq'])->toBe(0)
        ->and($ashaView['min_delivered_seq'])->toBe(2);

    $body = test()->withToken($ravi)->getJson('/api/v1/conversations')->assertOk()->getContent();
    expect($body)->not->toContain('read_receipts')->and($body)->not->toContain('receipts');

    // -- and back on, mid-flight ---------------------------------------------
    rrtSet($asha, true)->assertOk();

    // Property 3: the same endpoint, no restart, no new advance, no cache to invalidate.
    // Masking happens at serve, so the stored watermarks that were being withheld a line ago
    // are the ones that come back.
    $restored = conversationIn(delta($ravi), $cid);

    expect(rrtEntry($restored, $ashaId)['last_read_seq'])->toBe(2)
        ->and(rrtEntry($restored, $ashaId)['last_read_at'])->not->toBeNull()
        ->and($restored['min_read_seq'])->toBe(2)
        ->and(conversationIn(delta($asha), $cid)['min_read_seq'])->toBe(2)
        ->and(rrtEntry(conversationIn(delta($asha), $cid), $raviId)['last_read_seq'])->toBe(3);
});

it('reports a withheld DM peer as delivered but never read, and honestly again when the toggle returns', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $message = (int) send($ravi, $cid, 'did you see this')->assertStatus(201)->json('d.message_id');

    rrtRead($asha, $cid, 1)->assertNoContent();

    // Honest first, so what follows removes a fact that was demonstrably there.
    expect(rrtReceipts($ravi, $message)[$ashaId])
        ->toMatchArray(['user_id' => $ashaId, 'delivered' => true, 'read' => true]);
    expect(rrtReceipts($ravi, $message)[$ashaId]['read_at'])->not->toBeNull();

    rrtSet($asha, false)->assertOk();

    $masked = rrtReceipts($ravi, $message)[$ashaId];

    // Point (c). `delivered` stays true and `read` goes false with a null timestamp -- which
    // is byte-identical to a peer who received the message and has not opened it.
    expect($masked)->toBe(['user_id' => $ashaId, 'delivered' => true, 'read' => false, 'read_at' => null]);

    // The row is still THERE. Filtering the peer out would let a sender count the recipients
    // and infer the setting from the arithmetic.
    expect(rrtReceipts($ravi, $message))->toHaveCount(1);

    rrtSet($asha, true)->assertOk();

    // Evaluated at serve, so the stored watermark was never lost.
    $back = rrtReceipts($ravi, $message)[$ashaId];

    expect($back['read'])->toBeTrue()
        ->and($back['delivered'])->toBeTrue()
        ->and($back['read_at'])->toMatch('/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$/');
});

it('exempts groups at every point: the aggregate moves, the frame fires, and the detail names the reader', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['token' => $bo, 'user' => $boUser] = signIn('rrt-bo@example.com', 'rrt_bo');

    $ashaId = (int) $ashaUser->id;
    $boId = (int) $boUser->id;

    $cid = (int) createGroup($ravi, ['asha', 'rrt_bo'])->assertStatus(201)->json('conversation.id');

    // `createGroup` mints `group_created` at seq 1 and advances the CREATOR's watermarks to
    // it, so ravi's message lands at seq 2 with asha and bo the only members still on the
    // floor.
    $ack = send($ravi, $cid, 'kickoff at six')->assertStatus(201);
    $message = (int) $ack->json('d.message_id');
    $seq = (int) $ack->json('d.seq');

    expect($seq)->toBe(2);

    // ASHA is the member with receipts off, and deliberately the LAST to read: the group MIN
    // sits at 0 until she crosses, so the aggregate advance below is caused by her read and by
    // nothing else. Were the group not exempt, the minimum would be pinned at 0 forever and
    // every member's tick would stall.
    rrtSet($asha, false)->assertOk();
    rrtRead($bo, $cid, $seq)->assertNoContent();

    expect(conversationIn(delta($ravi), $cid)['min_read_seq'])->toBe(0);

    Event::fake([TicksUpdated::class, ReadUpdated::class]);

    rrtRead($asha, $cid, $seq)->assertNoContent();

    // The group frame fires on her crossing and carries the moved aggregate.
    Event::assertDispatched(TicksUpdated::class, function (TicksUpdated $event) use ($cid, $seq) {
        expect($event->conversationId)->toBe($cid)
            ->and($event->payload)->toBe(['read_seq' => $seq, 'delivered_seq' => $seq]);

        return true;
    });

    // And no per-user read frame to any peer, because that is the group branch's own rule and
    // not something the receipts toggle may be credited with.
    Event::assertDispatchedTimes(ReadUpdated::class, 1);
    Event::assertDispatched(ReadUpdated::class, fn (ReadUpdated $e) => $e->userIds === [$ashaId]
        && $e->payload['user_id'] === $ashaId);

    // Point (b), group arm: every member's delta row carries the moved minimum, the member
    // with the setting off included.
    foreach (['ravi' => $ravi, 'asha' => $asha, 'bo' => $bo] as $who => $token) {
        expect(conversationIn(delta($token), $cid)['min_read_seq'])->toBe($seq, "{$who}'s delta");
    }

    // Point (c), group arm: the detail still names her as a reader. The disclosure predicate
    // short-circuits on `c.type = 'group'`, so neither party's flag is consulted at all.
    $report = rrtReceipts($ravi, $message);

    expect($report[$ashaId])->toMatchArray(['delivered' => true, 'read' => true])
        ->and($report[$ashaId]['read_at'])->not->toBeNull()
        ->and($report[$boId])->toMatchArray(['delivered' => true, 'read' => true]);
});

it('still converges the reader own devices and clears their own unread when they are the one hiding', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    foreach (range(1, 3) as $i) {
        send($asha, $cid, "m{$i}")->assertStatus(201);
    }

    // RAVI hides, then RAVI reads. Self-synchronisation is not disclosure: his second handset
    // must still clear the same chat row, so the frame is emitted and addressed to him --
    // suppressing it entirely would be the easy wrong implementation of "withhold".
    rrtSet($ravi, false)->assertOk();

    expect(conversationIn(delta($ravi), $cid)['unread_count'])->toBe(3);

    Event::fake([ReadUpdated::class, DeliveredUpdated::class]);

    rrtRead($ravi, $cid, 3)->assertNoContent();

    Event::assertDispatched(ReadUpdated::class, function (ReadUpdated $event) use ($cid, $raviId) {
        expect($event->userIds)->toBe([$raviId])
            ->and($event->conversationId)->toBe($cid)
            // Both channel names -- see the identical assertion earlier in this file for why.
            ->and(array_map(fn ($c) => (string) $c, $event->broadcastOn()))->toEqualCanonicalizing([
                'private-user.'.$raviId,
                'presence-user.'.$raviId,
            ])
            ->and($event->payload['user_id'])->toBe($raviId);

        return true;
    });

    Event::assertDispatched(DeliveredUpdated::class, fn (DeliveredUpdated $e) => count($e->userIds) === 2);

    // Property: the WRITE is untouched by the setting. His own row and his own unread count
    // are computed from the watermark that really moved, so hiding costs him nothing in his
    // own client.
    $own = conversationIn(delta($ravi), $cid);

    expect($own['unread_count'])->toBe(0)
        ->and(rrtEntry($own, $raviId)['last_read_seq'])->toBe(3)
        ->and(rrtEntry($own, $raviId)['last_read_at'])->not->toBeNull();

    // And the peer sees nothing of it -- the same flag, read from the other end.
    expect(rrtEntry(conversationIn(delta($asha), $cid), $raviId)['last_read_seq'])->toBe(0)
        ->and(rrtEntry(conversationIn(delta($asha), $cid), $raviId)['last_read_at'])->toBeNull();
});

it('leaves Saved Messages own read state honest under the user own toggle', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    $raviId = (int) $raviUser->id;

    // Saved Messages is the same DM code path with `lo = hi = self`, so it has exactly ONE
    // participant row -- which means `bool_and(read_receipts)` over its participants is the
    // user's OWN flag and the DM masking arm engages when they hide from everyone else. There
    // is no peer for it to withhold from, and the entry it would mask is the requester's own,
    // which is exempt: the mask must therefore be a no-op on the row.
    $saved = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $raviId])
        ->assertOk()->json('conversation.id');

    foreach (range(1, 3) as $i) {
        send($ravi, $saved, "note {$i}")->assertStatus(201);
    }

    // Sending advances the sender's own watermark, so a self-DM is never unread by
    // construction.
    DB::update(
        'UPDATE participants SET last_read_seq = 1 WHERE conversation_id = :cid AND user_id = :uid',
        ['cid' => $saved, 'uid' => $raviId],
    );

    rrtSet($ravi, false)->assertOk();

    $before = conversationIn(delta($ravi), $saved);

    expect($before['participants'])->toHaveCount(1)
        ->and($before['unread_count'])->toBe(2)
        ->and(rrtEntry($before, $raviId)['last_read_seq'])->toBe(1);

    Event::fake([ReadUpdated::class]);

    rrtRead($ravi, $saved, 3)->assertNoContent();

    // The audience is `[$raviId]` either way here, so the toggle changes nothing observable
    // about the frame: with one participant the withheld list and the full list are the same
    // list.
    Event::assertDispatched(ReadUpdated::class, fn (ReadUpdated $e) => $e->userIds === [$raviId]);

    $after = conversationIn(delta($ravi), $saved);

    expect(rrtEntry($after, $raviId)['last_read_seq'])->toBe(3)
        ->and(rrtEntry($after, $raviId)['last_read_at'])->not->toBeNull()
        ->and(rrtEntry($after, $raviId)['last_delivered_seq'])->toBe(3)
        ->and($after['unread_count'])->toBe(0)
        // Delivered is never masked anywhere, so the aggregate beside the row agrees with it.
        ->and($after['min_delivered_seq'])->toBe(3);

    /*
     * `receipts_disclosed` is `bool_and()` over the conversation's live participants, and Saved
     * Messages has exactly one -- so the predicate degenerates to the user's own flag, and a
     * naive `type === 'dm' && ! disclosed` mask served `min_read_seq` as 0 while the sole
     * participant row beside it honestly reported 3: a payload contradicting itself, and a
     * client drawing its own notes as permanently unticked.
     */
    expect($after['min_read_seq'])->toBe(3);
});

it('turns the peer read state back on for the next serve after Saved Messages hiding', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    $raviId = (int) $raviUser->id;

    $saved = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $raviId])
        ->assertOk()->json('conversation.id');

    send($ravi, $saved, 'a note to self')->assertStatus(201);

    rrtSet($ravi, false)->assertOk();
    rrtSet($ravi, true)->assertOk();

    $view = conversationIn(delta($ravi), $saved);

    expect($view['min_read_seq'])->toBe(1)
        ->and($view['min_delivered_seq'])->toBe(1)
        ->and(rrtEntry($view, $raviId)['last_read_seq'])->toBe(1)
        ->and($view['unread_count'])->toBe(0);
});
