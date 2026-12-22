<?php

declare(strict_types=1);

use App\Events\DeliveredUpdated;
use App\Events\ReadUpdated;
use App\Events\TypingChanged;
use Illuminate\Support\Facades\Event;
use Illuminate\Testing\TestResponse;

/*
 * The gate is not only about where the conversation appears. While it stands, six surfaces stop
 * answering, and each is reachable without the other five -- so a regression in any one of them
 * would leak past a gate the other five still honour, and no test exercising only its neighbour
 * would notice. This is `ReadReceiptsToggleTest`'s organising principle applied to a second
 * predicate.
 */

/** `POST /conversations/{id}/read` -- the only way a read watermark advances. */
function rndRead(string $token, int $cid, int $seq): TestResponse
{
    return test()->withToken($token)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => $seq]]);
}

/** `POST /conversations/{id}/delivered` -- the only way a delivered watermark advances. */
function rndDelivered(string $token, int $cid, int $seq): TestResponse
{
    return test()->withToken($token)->postJson("/api/v1/conversations/{$cid}/delivered", ['d' => ['seq' => $seq]]);
}

/** `POST /conversations/{id}/typing`. */
function rndTyping(string $token, int $cid): TestResponse
{
    return test()->withToken($token)->postJson("/api/v1/conversations/{$cid}/typing", ['d' => ['on' => true]]);
}

/** A text story, which needs a palette. */
function rndStory(string $token): int
{
    return (int) test()->withToken($token)
        ->postJson('/api/v1/stories', ['body' => 'from the roof', 'palette' => 3])
        ->assertCreated()
        ->json('story.id');
}

/** The ids in a viewer's story strip -- empty when nobody is in their audience. */
function rndStrip(string $token): array
{
    $peers = test()->withToken($token)->getJson('/api/v1/stories')->assertOk()->json('peers');

    return array_map(static fn (array $peer): int => (int) $peer['stories'][0]['id'], $peers);
}

/**
 * One participant entry out of a serialised conversation, by user id rather than by position:
 * a DM's rows are ordered by `user_id`, so a positional assertion would silently swap which
 * side it pinned when the fixture's ids landed the other way round.
 */
function rndEntry(string $token, int $cid, int $userId): array
{
    foreach (conversationIn(delta($token), $cid)['participants'] as $entry) {
        if ($entry['user_id'] === $userId) {
            return $entry;
        }
    }

    return [];
}

it('withholds read state from a requester at all three points, until it is accepted', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = requestPair();

    $messageId = (int) send($ravi, $cid, 'hi')->assertStatus(201)->json('d.message_id');

    Event::fake([ReadUpdated::class]);

    rndRead($asha, $cid, 1)->assertNoContent();

    // (a) THE LIVE FRAME. Addressed to the reader's own devices alone, exactly as a receipts
    //    toggle addresses it -- self-synchronisation is not disclosure, and the requester is
    //    told nothing.
    Event::assertDispatched(
        ReadUpdated::class,
        fn (ReadUpdated $event) => $event->conversationId === $cid && $event->userIds === [$ashaId],
    );

    // (b) THE DURABLE DELTA. The peer's read watermark serves as its empty values, and the
    //    aggregate follows.
    $row = conversationIn(delta($ravi), $cid);

    expect(rndEntry($ravi, $cid, $ashaId)['last_read_seq'])->toBe(0)
        ->and(rndEntry($ravi, $cid, $ashaId)['last_read_at'])->toBeNull()
        ->and($row['min_read_seq'])->toBe(0)
        // Reading advances the delivered watermark too (`AdvanceRead` carries the GREATEST),
        // so the delivered pair is withheld here for its OWN rule -- see the case below, which
        // is where that rule is proven.
        ->and(rndEntry($ravi, $cid, $ashaId)['last_delivered_seq'])->toBe(0);

    // (c) THE PER-MESSAGE SHEET.
    $sheet = test()->withToken($ravi)->getJson("/api/v1/messages/{$messageId}/receipts")
        ->assertOk()->json('recipients');

    expect($sheet)->toHaveCount(1)
        ->and($sheet[0]['user_id'])->toBe($ashaId)
        ->and($sheet[0]['read'])->toBeFalse()
        ->and($sheet[0]['read_at'])->toBeNull()
        // Blank, not delivered-but-unread. A single tick that is false while her phone is off
        // and true the moment it syncs is the beacon under another name, refreshable per
        // message on the requester's own clock.
        ->and($sheet[0]['delivered'])->toBeFalse();

    // AND THEN IT IS ACCEPTED -- the same three points, disclosing, with no second read and no
    // cache to flush. Evaluated at serve, never at store: the watermark asha wrote while
    // unaccepted is the one that now shows.
    acceptConversation($asha, $cid)->assertNoContent();

    $after = test()->withToken($ravi)->getJson("/api/v1/messages/{$messageId}/receipts")
        ->assertOk()->json('recipients');

    expect(rndEntry($ravi, $cid, $ashaId)['last_read_seq'])->toBe(1)
        ->and(conversationIn(delta($ravi), $cid)['min_read_seq'])->toBe(1)
        ->and($after[0]['read'])->toBeTrue()
        ->and($after[0]['read_at'])->not->toBeNull()
        // And the delivered tick with it, from the same watermark asha wrote while unaccepted
        // -- masked at serve, never at store.
        ->and($after[0]['delivered'])->toBeTrue()
        ->and($raviId)->toBeInt();
});

it('withholds the whole delivered pair from a requester, on every carrier', function () {
    /*
     * `last_delivered_at` is the instant a device of the recipient's answered for a message. A
     * requester who can read it polls the person who never answered them at will -- send,
     * refresh, watch the stamp move, learn they are awake -- while `GET /presence/{id}` answers
     * `unavailable` byte for byte. Six quiet signals were withheld and this one open carrier
     * made all six pointless.
     */
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = requestPair();

    $messageId = (int) send($ravi, $cid, 'hi')->assertStatus(201)->json('d.message_id');

    Event::fake([DeliveredUpdated::class]);

    rndDelivered($asha, $cid, 1)->assertNoContent();

    // (a) THE LIVE FRAME, addressed to the acknowledging user's OWN devices --
    //    `Participants::of()` would have put it on the requester's channel. Not
    //    `ofAcceptedConversation()`, which is right for typing and wrong here: a second handset
    //    of asha's must still converge on her own watermark.
    Event::assertDispatched(
        DeliveredUpdated::class,
        fn (DeliveredUpdated $event) => $event->conversationId === $cid && $event->userIds === [$ashaId],
    );

    // (b) THE DURABLE DELTA. Neither half of the pair crosses, and the aggregate the client
    //    draws a DM's tick from follows them -- serving the true minimum beside a masked row
    //    would hand back what the mask withheld.
    expect(rndEntry($ravi, $cid, $ashaId)['last_delivered_seq'])->toBe(0)
        ->and(rndEntry($ravi, $cid, $ashaId)['last_delivered_at'])->toBeNull()
        ->and(conversationIn(delta($ravi), $cid)['min_delivered_seq'])->toBe(0)
        ->and(rndEntry($ravi, $cid, $raviId)['last_delivered_seq'])->toBe(1)
        ->and(rndEntry($ravi, $cid, $raviId)['last_delivered_at'])->not->toBeNull()
        // And symmetric, because consent is a property of the conversation: the recipient
        // reads no clock off the stranger either.
        ->and(rndEntry($asha, $cid, $raviId)['last_delivered_seq'])->toBe(0)
        ->and(rndEntry($asha, $cid, $raviId)['last_delivered_at'])->toBeNull()
        ->and(rndEntry($asha, $cid, $ashaId)['last_delivered_at'])->not->toBeNull();

    // (c) THE PER-MESSAGE SHEET, which is the third carrier of the same fact and the one a
    //    poller would reach for once the delta went quiet.
    $sheet = test()->withToken($ravi)->getJson("/api/v1/messages/{$messageId}/receipts")
        ->assertOk()->json('recipients');

    expect($sheet)->toHaveCount(1)
        ->and($sheet[0]['user_id'])->toBe($ashaId)
        ->and($sheet[0]['delivered'])->toBeFalse();

    // AND THEN IT IS ACCEPTED. Evaluated at serve, never at store, so the pair asha wrote
    // while unaccepted is the one that now shows -- the sheet's tick included, off the same
    // watermark, with no second acknowledgement -- and the frame reaches the whole
    // conversation from the next one on.
    acceptConversation($asha, $cid)->assertNoContent();

    expect(test()->withToken($ravi)->getJson("/api/v1/messages/{$messageId}/receipts")
        ->assertOk()->json('recipients.0.delivered'))->toBeTrue();

    send($ravi, $cid, 'still there?')->assertStatus(201);

    rndDelivered($asha, $cid, 2)->assertNoContent();

    Event::assertDispatched(
        DeliveredUpdated::class,
        fn (DeliveredUpdated $event) => $event->conversationId === $cid
            && collect($event->userIds)->sort()->values()->all()
                === collect([$raviId, $ashaId])->sort()->values()->all(),
    );

    expect(rndEntry($ravi, $cid, $ashaId)['last_delivered_at'])->not->toBeNull()
        ->and(rndEntry($ravi, $cid, $ashaId)['last_delivered_seq'])->toBe(2)
        ->and(conversationIn(delta($ravi), $cid)['min_delivered_seq'])->toBe(2);
});

it('relays no typing while the conversation is a request, in either direction', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = requestPair();

    Event::fake([TypingChanged::class]);

    // The recipient composing is the one that matters: a stranger must not learn that the
    // person they wrote to is answering -- that is presence under another name, on the one
    // surface with no durable record to mask afterwards.
    rndTyping($asha, $cid)->assertNoContent();

    // And the requester's own keystrokes stop here too, because consent is a property of the
    // conversation rather than of a direction.
    rndTyping($ravi, $cid)->assertNoContent();

    Event::assertNotDispatched(TypingChanged::class);

    acceptConversation($asha, $cid)->assertNoContent();

    rndTyping($asha, $cid)->assertNoContent();

    Event::assertDispatched(
        TypingChanged::class,
        fn (TypingChanged $event) => $event->conversationId === $cid
            && $event->userIds === [$raviId]
            && $ashaId > 0,
    );
});

it('keeps a story strip out of an unaccepted request, in either direction', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = requestPair();

    $raviStory = rndStory($ravi);
    $ashaStory = rndStory($asha);

    // Without this, anybody who can type a handle takes a stranger's whole strip with one
    // `POST /conversations` and no message sent.
    expect(rndStrip($ravi))->toBe([])
        ->and(rndStrip($asha))->toBe([]);

    // The bytes route and the view write fold into the same 404 as the strip's silence, on
    // every read alike -- existence is exactly as private as content, which is the audience
    // predicate's own rule.
    test()->withToken($ravi)->getJson("/api/v1/stories/{$ashaStory}/file")->assertNotFound();
    test()->withToken($asha)->postJson("/api/v1/stories/{$raviStory}/view")->assertNotFound();

    acceptConversation($asha, $cid)->assertNoContent();

    // Evaluated at READ time, so acceptance reveals both strips in the same instant with no
    // precomputed set to go stale.
    expect(rndStrip($ravi))->toBe([$ashaStory])
        ->and(rndStrip($asha))->toBe([$raviStory]);

    test()->withToken($asha)->postJson("/api/v1/stories/{$raviStory}/view")->assertNoContent();
});
