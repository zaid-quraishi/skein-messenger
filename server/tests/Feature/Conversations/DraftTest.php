<?php

declare(strict_types=1);

use App\Support\Scrub;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Route;
use Illuminate\Testing\TestResponse;

/**
 * The database's own clock, offset, and formatted the way the wire formats it.
 *
 * Truncated to the millisecond by `toIso8601ZuluString`, which is what every client sends and
 * what `draft_updated_at`'s `timestamptz(3)` stores without rounding it again.
 */
function draftStamp(string $offset = '0 seconds'): string
{
    $at = (string) DB::selectOne("SELECT (now() + interval '{$offset}') AS at")->at;

    return CarbonImmutable::parse($at)->toIso8601ZuluString('millisecond');
}

/** `PUT /conversations/{id}/draft`, the whole endpoint in one line. */
function draftPut(string $token, int $cid, ?string $draft, string $updatedAt): TestResponse
{
    return test()->withToken($token)
        ->putJson("/api/v1/conversations/{$cid}/draft", ['draft' => $draft, 'updated_at' => $updatedAt]);
}

/**
 * The same call, asserting the answer the endpoint now gives -- `200 {"stored": true|false}`
 * rather than a 204 that means both things.
 */
function draftStored(string $token, int $cid, ?string $draft, string $updatedAt): TestResponse
{
    return draftPut($token, $cid, $draft, $updatedAt)->assertOk()->assertJsonPath('stored', true);
}

function draftRefused(string $token, int $cid, ?string $draft, string $updatedAt): TestResponse
{
    return draftPut($token, $cid, $draft, $updatedAt)->assertOk()->assertJsonPath('stored', false);
}

/**
 * The stored row, read directly. What the endpoint did is a fact about the column, and the
 * delta is asserted separately.
 *
 * @return array{draft: ?string, draft_updated_at: ?string}
 */
function draftRow(int $cid, int $userId): array
{
    $row = DB::selectOne(
        'SELECT draft, draft_updated_at FROM participants WHERE conversation_id = :cid AND user_id = :uid',
        ['cid' => $cid, 'uid' => $userId],
    );

    return ['draft' => $row->draft, 'draft_updated_at' => $row->draft_updated_at];
}

it('stores a draft on the writer own row and reports that it stored it', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'asha_id' => $her, 'cid' => $cid] = pair();

    draftStored($ravi, $cid, 'see you at seven', draftStamp());

    expect(draftRow($cid, $me)['draft'])->toBe('see you at seven')
        // The peer's row on the same conversation is untouched: the statement is scoped by
        // `user_id`, not by anything the caller supplied.
        ->and(draftRow($cid, $her)['draft'])->toBeNull();
});

it('refuses a draft stamped older than the stored one, and says it refused', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'cid' => $cid] = pair();

    $newer = draftStamp('+10 seconds');

    draftStored($ravi, $cid, 'the newer text', $newer);

    // The slow request: it left first and arrives second, and it must lose. 200 either way --
    // "older than what is stored" is a normal outcome of typing on two devices, and there is
    // nothing for a client to retry -- but `stored: false` says so, because the loser must not
    // record a sync.
    draftRefused($ravi, $cid, 'the older text', draftStamp('-10 seconds'));

    expect(draftRow($cid, $me)['draft'])->toBe('the newer text');

    // ...and the loser did not advance the stamp either, so a THIRD request between the two
    // instants still loses. A rule that let losers move the clock would let two slow devices
    // ratchet each other past the winner.
    draftRefused($ravi, $cid, 'the middling text', draftStamp('+5 seconds'));

    expect(draftRow($cid, $me)['draft'])->toBe('the newer text');

    // The EQUAL case is a refusal too: the rule is strictly newer. That is what stops a device
    // re-sending its last debounced stamp from resurrecting text a send cleared at that very
    // millisecond.
    draftRefused($ravi, $cid, 'the same instant', $newer);

    expect(draftRow($cid, $me)['draft'])->toBe('the newer text');
});

it('makes a clear obey the stamp rule in both directions', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'cid' => $cid] = pair();

    draftStored($ravi, $cid, 'half a thought', draftStamp());

    // A STALE clear must not wipe a newer draft, or closing a chat on a phone that has been in
    // a tunnel would empty the desk's composer.
    draftRefused($ravi, $cid, null, draftStamp('-10 seconds'));

    expect(draftRow($cid, $me)['draft'])->toBe('half a thought');

    draftStored($ravi, $cid, null, draftStamp('+10 seconds'));

    expect(draftRow($cid, $me)['draft'])->toBeNull();

    // Blank, whitespace-only and zero-width-only are that same clear, because
    // `BodyNormaliser::caption()` says so: the composer's "empty" and the API's are one
    // definition, so a client never has to decide which of its blank states means null.
    draftStored($ravi, $cid, 'back again', draftStamp('+20 seconds'));
    draftStored($ravi, $cid, "  \u{200B}\n ", draftStamp('+30 seconds'));

    expect(draftRow($cid, $me)['draft'])->toBeNull();
});

it('bounds and normalises a draft by the message body validator and no other', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'cid' => $cid] = pair();

    $max = (int) config('skein.body_max_codepoints');

    // The ceiling IS the body's, reached through the body's own validator, so there is no
    // second limit to keep in step. `body` rather than `draft` in the error is the deliberate
    // half of that: every reason a draft is refused is a reason the send would have been
    // refused, and one rule gets one vocabulary.
    draftPut($ravi, $cid, str_repeat('a', $max + 1), draftStamp())
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.body', ['too_long']);

    expect(draftRow($cid, $me)['draft'])->toBeNull();

    draftStored($ravi, $cid, str_repeat('a', $max), draftStamp('+1 second'));

    expect(mb_strlen((string) draftRow($cid, $me)['draft'], 'UTF-8'))->toBe($max);

    // NFC runs before the length check and the trim after it, exactly as for a body: a
    // decomposed "e" plus a combining acute is stored precomposed, so two devices agree both
    // on what they are comparing and on what it cost.
    draftStored($ravi, $cid, "  cafe\u{0301}  ", draftStamp('+2 seconds'));

    expect(draftRow($cid, $me)['draft'])->toBe("caf\u{00E9}");
});

it('carries a draft to the writer other devices on the ordinary delta, and to nobody else', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    // A second handset on the same account. The delta is keyed on the USER, so this is the
    // path a draft actually travels: no new feed, no new cursor.
    ['token' => $desk] = signIn('ravi@example.com', null, 'MacBook');

    $before = conversationIn(delta($desk), $cid);

    expect($before)->not->toHaveKey('draft')
        ->and($before)->not->toHaveKey('draft_updated_at');

    $cursor = agePriorState();
    $stamp = draftStamp();

    draftStored($ravi, $cid, 'meet at the usual place', $stamp);

    // Condition (1) of the delta: the setter bumped `participants.updated_at`, so a
    // cursor-bearing poll returns the row with nothing else having moved.
    $row = conversationIn(delta($desk, ['since' => $cursor]), $cid);

    expect($row)->not->toBeNull()
        ->and($row['draft'])->toBe('meet at the usual place')
        // Stamped through `Present::stamp` like every timestamp on the wire, and it is the
        // CLIENT's own stamp coming back -- which is the value the other device compares its
        // local one against.
        ->and($row['draft_updated_at'])->toBe($stamp);

    // The peer shares the conversation and sees none of it. Scoped by the serialiser's own
    // `p.user_id = :me` join, so it is structural rather than a filter somebody has to
    // remember.
    $hers = conversationIn(delta($asha), $cid);

    expect($hers)->not->toBeNull()
        ->and($hers)->not->toHaveKey('draft')
        ->and($hers)->not->toHaveKey('draft_updated_at');

    // Nor does the roster read, the other place a participant row is serialised.
    $roster = test()->withToken($asha)->getJson("/api/v1/conversations/{$cid}/participants")
        ->assertOk()->json();

    expect(json_encode($roster, JSON_THROW_ON_ERROR))->not->toContain('meet at the usual place');
});

it('clears the sender draft inside the send transaction', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'asha' => $asha, 'asha_id' => $her, 'cid' => $cid] = pair();

    ['token' => $desk] = signIn('ravi@example.com', null, 'MacBook');

    draftStored($ravi, $cid, 'a sentence in progress', draftStamp('-1 minute'));
    draftStored($asha, $cid, 'her own half sentence', draftStamp('-1 minute'));

    send($ravi, $cid, 'a sentence in progress, finished')->assertCreated();

    // The row, and the wire the other handset reads: the composer over there empties on its
    // next delta with no second request from the phone.
    expect(draftRow($cid, $me)['draft'])->toBeNull()
        ->and(conversationIn(delta($desk), $cid))->not->toHaveKey('draft');

    // The RECIPIENT's draft in the same conversation is untouched. A message arriving must
    // never empty somebody else's composer.
    expect(draftRow($cid, $her)['draft'])->toBe('her own half sentence');
});

it('refuses a draft PUT that crosses the send which cleared it', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'cid' => $cid] = pair();

    $inFlight = draftStamp('-1 second');

    send($ravi, $cid, 'sent from the phone')->assertCreated();

    $clearedAt = draftRow($cid, $me)['draft_updated_at'];

    expect($clearedAt)->not->toBeNull();

    draftRefused($ravi, $cid, 'the words the send already sent', $inFlight);

    // Refused by the stamp rule, with no special case for it anywhere: the clear stamped
    // `now()`, which is after the instant the device typed.
    expect(draftRow($cid, $me)['draft'])->toBeNull()
        ->and(draftRow($cid, $me)['draft_updated_at'])->toBe($clearedAt);
});

it('stamps the clear even on a conversation that never held a draft', function () {
    ['ravi' => $ravi, 'ravi_id' => $me] = pair();
    ['user' => $bo] = signIn('bo@example.com', 'bo_carter');

    $fresh = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $bo->id])->json('conversation.id');

    $inFlight = draftStamp('-1 second');

    expect(draftRow($fresh, $me)['draft_updated_at'])->toBeNull();

    send($ravi, $fresh, 'first thing said here')->assertCreated();

    expect(draftRow($fresh, $me)['draft_updated_at'])->not->toBeNull();

    draftRefused($ravi, $fresh, 'a draft that predates the send', $inFlight);

    expect(draftRow($fresh, $me)['draft'])->toBeNull();
});

it('refuses a crossing PUT from a device whose clock runs ahead of the server', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'cid' => $cid] = pair();

    $fast = draftStamp('+1 minute');

    send($ravi, $cid, 'sent from the phone')->assertCreated();

    $clearedAt = draftRow($cid, $me)['draft_updated_at'];

    draftRefused($ravi, $cid, 'the words the send already sent', $fast);

    expect(draftRow($cid, $me)['draft'])->toBeNull()
        ->and(draftRow($cid, $me)['draft_updated_at'])->toBe($clearedAt);

    /*
     * ...and the clause is scoped to the seconds after THE SEND'S clear, not to the clock.
     * `draft_cleared_at` is the column it reads and the only column it reads -- backdate that
     * and the very same request from the very same fast device lands, so a device with a wrong
     * clock is delayed by the width of the flight window and is never locked out of the
     * feature.
     */
    DB::update(
        "UPDATE participants SET draft_cleared_at = now() - interval '10 seconds'
          WHERE conversation_id = :cid AND user_id = :uid",
        ['cid' => $cid, 'uid' => $me],
    );

    draftStored($ravi, $cid, 'and then the next thing they typed', $fast);

    expect(draftRow($cid, $me)['draft'])->toBe('and then the next thing they typed');
});

it('never takes the feature from a fast clocked device that has not sent', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'cid' => $cid] = pair();

    draftStored($ravi, $cid, 'half a sentence', draftStamp('+60 seconds'));
    draftStored($ravi, $cid, null, draftStamp('+61 seconds'));
    draftStored($ravi, $cid, 'the next thing they typed', draftStamp('+62 seconds'));

    expect(draftRow($cid, $me)['draft'])->toBe('the next thing they typed');
});

it('tells a fast clocked device when the seconds after its own send drop a new draft', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'cid' => $cid] = pair();

    /*
     * The cost of the clause, stated rather than hidden. Ravi's phone is forty seconds fast. He
     * sends, then immediately types something new -- no keystroke of his is stale and no
     * request crosses anything -- and the server cannot tell that PUT from the crossing one:
     * both carry a future stamp and both arrive after the clear. So it refuses.
     */
    send($ravi, $cid, 'on my way')->assertCreated();

    draftRefused($ravi, $cid, 'be there in ten', draftStamp('+40 seconds'));

    expect(draftRow($cid, $me)['draft'])->toBeNull();

    DB::update(
        "UPDATE participants SET draft_cleared_at = now() - interval '10 seconds'
          WHERE conversation_id = :cid AND user_id = :uid",
        ['cid' => $cid, 'uid' => $me],
    );

    draftStored($ravi, $cid, 'be there in ten', draftStamp('+40 seconds'));

    expect(draftRow($cid, $me)['draft'])->toBe('be there in ten');
});

it('refuses every unreachable conversation with the 404 the other setters give', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();
    ['token' => $stranger] = signIn('stranger@example.com', 'stranger');

    $group = (int) createGroup($ravi, ['asha'])->assertCreated()->json('conversation.id');
    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$group}/participants/me")->assertSuccessful();

    $stamp = draftStamp();

    $nonParticipant = draftPut($stranger, $cid, 'not mine', $stamp)->assertNotFound()->json();
    $departed = draftPut($asha, $group, 'not any more', $stamp)->assertNotFound()->json();
    $nothing = draftPut($ravi, 999_999, 'nowhere', $stamp)->assertNotFound()->json();

    expect($departed)->toBe($nonParticipant)
        ->and($nothing)->toBe($nonParticipant)
        ->and($nonParticipant['error']['code'])->toBe('not_found');
});

it('requires both fields, so a dropped key is never a silent clear', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'cid' => $cid] = pair();

    draftStored($ravi, $cid, 'still here', draftStamp());

    // `present` on `draft`: clearing is the key sent with null, never a lost key, so a payload
    // that dropped a field cannot be a destructive operation.
    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/draft", ['updated_at' => draftStamp('+1 minute')])
        ->assertStatus(422);

    // ...and a write with no stamp has no rule to be judged by, so it is refused rather than
    // assumed to be now.
    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/draft", ['draft' => 'no stamp'])
        ->assertStatus(422);

    expect(draftRow($cid, $me)['draft'])->toBe('still here');
});

it('carries its own named limiter at sixty a minute and spends nobody else bucket', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $throttles = array_values(array_filter(
        Route::getRoutes()->getByName('conversations.draft')->gatherMiddleware(),
        fn ($m) => is_string($m) && str_starts_with($m, 'throttle:'),
    ));

    // Named rather than blanket, unlike `/folder` and `/archived`: this is the one per-user
    // participant write carrying user text, so its worst case is not free.
    expect($throttles)->toBe(['throttle:draft']);

    for ($i = 0; $i < 60; $i++) {
        draftStored($ravi, $cid, "attempt {$i}", draftStamp('+'.($i + 1).' seconds'));
    }

    draftPut($ravi, $cid, 'one too many', draftStamp('+61 seconds'))->assertStatus(429);

    // Exhausting it spends nothing else: a user who has been typing must still be able to send
    // what they typed, and to read their chat list.
    send($ravi, $cid, 'and the message still goes')->assertCreated();

    expect(conversationIn(delta($ravi), $cid))->not->toBeNull();
});

it('prices the two new keys against the conversation row byte budget', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $bare = strlen((string) json_encode(conversationIn(delta($ravi), $cid), JSON_THROW_ON_ERROR));

    draftStored($ravi, $cid, 'see you at seven, at the usual place', draftStamp());

    $withDraft = strlen((string) json_encode(conversationIn(delta($ravi), $cid), JSON_THROW_ON_ERROR));

    expect($withDraft - $bare)->toBeGreaterThan(strlen('see you at seven, at the usual place'))
        ->and($withDraft - $bare)->toBeLessThan(strlen('see you at seven, at the usual place') + 70);
});

it('names the draft field so the existing scrub list already covers it', function () {
    // The mechanism, asserted rather than described -- the leak it prevents is silent, so this
    // is the only warning anybody would get. The end-to-end log assertion lives beside the
    // other content-leak cases, in `Feature/Observability/ContentLeakTest.php`.
    expect(Scrub::FORBIDDEN)->toContain('draft');
});
