<?php

declare(strict_types=1);

use App\Exceptions\ApiException;
use App\Support\GroupDescription;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;
use Illuminate\Testing\TestResponse;

/*
 * PUT /conversations/{id}/description -- the group description
 *
 * The description is the title's twin everywhere except in three places, and those three places
 * are what this file exists to pin.
 */

/**
 * `PUT /conversations/{id}/description` -- the single-field PUT the title uses.
 *
 * `$description` is `mixed` rather than `?string` because half of what this exists to submit
 * is not a string at all: an integer and an array are requests `GroupDescription` must refuse
 * over HTTP, and a typed parameter would refuse them in PHP instead -- which would test the
 * helper.
 */
function gdescSet(string $token, int $cid, mixed $description): TestResponse
{
    return test()->withToken($token)
        ->putJson("/api/v1/conversations/{$cid}/description", ['description' => $description]);
}

/** The stored column, which is the only authority on what was written. */
function gdescStored(int $cid): ?string
{
    $value = DB::table('conversations')->where('id', $cid)->value('description');

    return $value === null ? null : (string) $value;
}

/** `GET /conversations/{id}/participants` -- the ONE read that serves the text. */
function gdescRoster(string $token, int $cid): TestResponse
{
    return test()->withToken($token)->getJson("/api/v1/conversations/{$cid}/participants");
}

/**
 * `groupState()` plus the one column it does not select. Every "a refusal wrote nothing"
 * assertion below compares this whole value rather than naming the fields a particular refusal
 * might have touched -- `last_seq`/`last_rev` catch a consumed allocation, `updated_at`
 * catches a step 1 that committed, and the message count catches a minted system message.
 *
 * @return array<string, mixed>
 */
function gdescState(int $cid): array
{
    return groupState($cid) + ['description' => gdescStored($cid)];
}

/** The `description_changed` bodies, in `seq` order. @return list<array<string, mixed>> */
function gdescEvents(int $cid): array
{
    return array_values(array_filter(
        systemEvents($cid),
        static fn (array $event): bool => $event['k'] === SystemEvent::DESCRIPTION_CHANGED,
    ));
}

it('stores a multi-line description in normalised form, serves it on the roster, and keeps it out of the delta', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $before = gdescState($cid);

    // Two CRLF line endings a Windows client would send, and a four-break run a user produced
    // by leaning on Enter. Both are normalised, and the second is the reason the collapse
    // exists at all.
    gdescSet($ravi, $cid, "Kickoff 6pm sharp.\r\nPitch 3, near the gate.\r\n\r\n\r\n\r\nBring a light shirt.")
        ->assertNoContent();

    // One `\n` form, runs of three or more folded to exactly two: the stored bytes carry no
    // `\r` anywhere, so every client renders one thing.
    $stored = "Kickoff 6pm sharp.\nPitch 3, near the gate.\n\nBring a light shirt.";

    expect(gdescStored($cid))->toBe($stored)
        ->and(gdescStored($cid))->not->toContain("\r");

    // The roster read is the ONE place the text is served, and it serves it to any current
    // participant -- reading the description is not an admin power.
    expect(gdescRoster($ravi, $cid)->assertOk()->json('description'))->toBe($stored)
        ->and(gdescRoster($asha, $cid)->assertOk()->json('description'))->toBe($stored);

    /* Exactly one `description_changed`, naming the acting admin and carrying NO `v`. */
    expect(systemEvents($cid)[1])->toBe(['seq' => 2, 'k' => SystemEvent::DESCRIPTION_CHANGED, 'a' => (int) $raviUser->id])
        ->and(array_key_exists('v', systemEvents($cid)[1]))->toBeFalse()
        ->and(gdescEvents($cid))->toHaveCount(1);

    /*
     * And the chat-list payload does not carry it -- by key ABSENCE, not by a null. A null
     * would cost the bytes anyway and would be a shape clients could start depending on, so
     * the serialiser must never emit the key.
     */
    $row = conversationIn(delta($asha), $cid);

    expect($row)->not->toBeNull()
        ->and(array_key_exists('description', $row))->toBeFalse();

    // The delta row does not carry the value, but it still MOVED -- which is the whole reason
    // a device knows to re-open the roster. One seq and one rev consumed, exactly what a title
    // change costs.
    $after = gdescState($cid);

    expect((int) $after['conversation']['last_seq'])->toBe((int) $before['conversation']['last_seq'] + 1)
        ->and((int) $after['conversation']['last_rev'])->toBe((int) $before['conversation']['last_rev'] + 1);

    // And the roster is gated by participation, so the text is exactly as private as
    // membership: a non-participant cannot even ask for it.
    ['token' => $outsider] = signIn('bo@example.com', 'bo_carter');

    gdescRoster($outsider, $cid)->assertNotFound();
});

it('rides the edit-info permission exactly as the title does, before and after an admin opens it', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['token' => $outsider] = signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    $before = gdescState($cid);

    // `members_can_edit_info` defaults to false, so the description is admin-only and a member
    // is told the refusal a member already understands.
    gdescSet($asha, $cid, 'Members should not write this')
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.role', ['admin_required']);

    /*
     * The permission gate runs BEFORE the normaliser -- `ConversationGate::group` with
     * `requireEditInfo: true` refuses in the controller, so the request body is never even
     * examined. Pinned with a submission that is ALSO over length: a refused member learns
     * their role, never the shape of a field they are not allowed to write, and the server
     * does no normalisation work for them.
     */
    gdescSet($asha, $cid, str_repeat('a', GroupDescription::MAX_CODEPOINTS + 1))
        ->assertStatus(422)
        ->assertJsonPath('error.fields.role', ['admin_required']);

    // And a non-participant is the indistinguishable 404, never `admin_required`: membership
    // is not disclosed by the shape of a refusal.
    gdescSet($outsider, $cid, 'Not mine')->assertNotFound();

    expect(gdescState($cid))->toBe($before);

    // The admin opens the flag -- one setting per call, admin-only whatever the flag itself
    // says, because members may not govern what members may do.
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/permissions", [
        'setting' => 'members_can_edit_info',
        'value' => true,
    ])->assertNoContent();

    // The same member, the same request, now accepted -- and the system message names the
    // MEMBER as actor, so history records who actually wrote it rather than who was allowed
    // to.
    gdescSet($asha, $cid, 'Kickoff 6pm sharp.')->assertNoContent();

    // seq 3, not 4: the group creation took 1 and the permission change took 2, and NONE of
    // the three refusals above consumed an allocation -- the pre-gate turned each away before
    // `MembershipTransaction` was entered.
    expect(gdescStored($cid))->toBe('Kickoff 6pm sharp.')
        ->and(gdescEvents($cid))->toBe([
            ['seq' => 3, 'k' => SystemEvent::DESCRIPTION_CHANGED, 'a' => (int) $ashaUser->id],
        ]);
});

it('rejects 2049 code points after normalisation without truncating, and accepts exactly 2048', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $cid = (int) createGroup($ravi, [])->assertStatus(201)->json('conversation.id');
    $max = GroupDescription::MAX_CODEPOINTS;

    gdescSet($ravi, $cid, 'Keep me')->assertNoContent();
    $before = gdescState($cid);

    // Over the ceiling is REJECTED, never truncated, and permanently (422) so an outbox drops
    // it rather than retrying a request that can never succeed.
    gdescSet($ravi, $cid, str_repeat('a', $max + 1))
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.description', ['too_long']);

    expect(gdescState($cid))->toBe($before)
        ->and(gdescStored($cid))->toBe('Keep me');

    gdescSet($ravi, $cid, str_repeat('a', $max))->assertNoContent();

    expect(mb_strlen((string) gdescStored($cid), 'UTF-8'))->toBe($max);

    /*
     * The combining-mark pair is what proves the ORDER: NFC composes `e` + U+0301 into a
     * single `é` before anything is counted, so 4096 code points on the wire are 2048 in the
     * column and are accepted, while 4098 on the wire are 2049 and are refused. Without
     * normalise-before-count, a client that sends decomposed text would hit a ceiling half the
     * size of the documented one.
     */
    gdescSet($ravi, $cid, str_repeat("e\u{0301}", $max))->assertNoContent();

    expect(mb_strlen((string) gdescStored($cid), 'UTF-8'))->toBe($max)
        ->and(gdescStored($cid))->toBe(str_repeat("\u{00E9}", $max));

    $atCeiling = gdescState($cid);

    gdescSet($ravi, $cid, str_repeat("e\u{0301}", $max + 1))
        ->assertStatus(422)
        ->assertJsonPath('error.fields.description', ['too_long']);

    expect(gdescState($cid))->toBe($atCeiling);
});

it('clears on an empty submission, and clearing an already-clear description mints nothing', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    $cid = (int) createGroup($ravi, [])->assertStatus(201)->json('conversation.id');

    gdescSet($ravi, $cid, 'Kickoff 6pm sharp.')->assertNoContent();

    /*
     * Empty means CLEAR. Note what the field actually receives: Laravel's global `TrimStrings`
     * strips whitespace and its invisible-character list, then `ConvertEmptyStringsToNull`
     * turns what is left into null -- so `""`, `" "` and an explicit null all arrive at the
     * action as null. That is fine here in a way it is NOT on `PATCH /me/profile` (which is
     * exempted from that middleware) because there is no third state to collapse: a
     * description has "some text" and "no text", and both spellings of the second mean the
     * same thing.
     */
    gdescSet($ravi, $cid, '')->assertNoContent();

    expect(gdescStored($cid))->toBeNull()
        ->and(gdescEvents($cid))->toBe([
            ['seq' => 2, 'k' => SystemEvent::DESCRIPTION_CHANGED, 'a' => (int) $raviUser->id],
            ['seq' => 3, 'k' => SystemEvent::DESCRIPTION_CHANGED, 'a' => (int) $raviUser->id],
        ]);

    // Clearing what is already clear is the ordinary `IS DISTINCT FROM` no-op: NULL IS
    // DISTINCT FROM NULL is false, step 1 matches nothing, the whole transaction rolls back
    // and no seq or rev is consumed. Success, not an error -- so a client retrying a lost
    // response is not punished for it.
    $cleared = gdescState($cid);

    gdescSet($ravi, $cid, '')->assertNoContent();
    gdescSet($ravi, $cid, null)->assertNoContent();
    gdescSet($ravi, $cid, "  \r\n \t ")->assertNoContent();
    gdescSet($ravi, $cid, "\u{200B}\u{2060}")->assertNoContent();

    expect(gdescState($cid))->toBe($cleared)
        ->and(gdescEvents($cid))->toHaveCount(2);

    /*
     * An explicit null is not a distinct verb, and this is the proof: with a description
     * present, null clears it and mints exactly as `""` did. One code path, two spellings, no
     * sentinel.
     */
    gdescSet($ravi, $cid, 'Back on again.')->assertNoContent();
    gdescSet($ravi, $cid, null)->assertNoContent();

    expect(gdescStored($cid))->toBeNull()
        ->and(gdescEvents($cid))->toHaveCount(4);

    // And an unchanged non-null value is the same silent no-op, on the same guard -- the
    // whitespace variant normalises to the identical stored bytes, so it is not a second event
    // for a description that did not change.
    gdescSet($ravi, $cid, 'Kickoff 6pm sharp.')->assertNoContent();
    $set = gdescState($cid);

    gdescSet($ravi, $cid, 'Kickoff 6pm sharp.')->assertNoContent();
    gdescSet($ravi, $cid, "  Kickoff 6pm sharp.\r\n")->assertNoContent();

    expect(gdescState($cid))->toBe($set)
        ->and(gdescEvents($cid))->toHaveCount(5);
});

it('refuses a description on a DM identically to a conversation that does not exist', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    /*
     * `ConversationGate::group()` filters `c.type = 'group'`, so a DM folds into the same 404
     * as a nonexistent id -- which is the `description IS NULL` CHECK constraint's rule
     * reaching this route without a predicate of its own, and without disclosing that the id
     * names a DM the requester is in.
     *
     * Compared as RAW BYTES rather than by status alone: "identically" is a claim about the
     * whole response, and a decoded assertion would pass on two bodies that differ in their
     * `message` or in a stray `fields` key.
     */
    $onDm = gdescSet($ravi, $cid, 'DMs have no description')->assertNotFound();
    $onNothing = gdescSet($ravi, $cid + 100_000, 'DMs have no description')->assertNotFound();

    expect($onDm->getContent())->toBe($onNothing->getContent())
        ->and($onDm->json('error.code'))->toBe('not_found')
        ->and(gdescStored($cid))->toBeNull();

    // The roster read is conversation-generic and a DM's two rows disclose nothing new, so it
    // answers -- with a null description, which is the constraint's value and the one shape a
    // client has to render either way.
    expect(gdescRoster($ravi, $cid)->assertOk()->json('description'))->toBeNull();
});

it('refuses a description that is not text, leaving the stored value untouched', function (mixed $description, string $rule) {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $cid = (int) createGroup($ravi, [])->assertStatus(201)->json('conversation.id');

    gdescSet($ravi, $cid, 'Keep me')->assertNoContent();
    $before = gdescState($cid);

    gdescSet($ravi, $cid, $description)
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.description', [$rule]);

    expect(gdescState($cid))->toBe($before)
        ->and(gdescStored($cid))->toBe('Keep me');
})->with([
    'a NUL byte' => ["Kickoff\u{0000}6pm", 'control_characters'],
    'an integer' => [42, 'invalid'],
    'a boolean' => [true, 'invalid'],
    'a list' => [['Kickoff 6pm sharp.'], 'invalid'],
    'an object' => [['text' => 'Kickoff 6pm sharp.'], 'invalid'],
]);

it('normalises at the class the way the endpoint cannot show', function (mixed $input, ?string $expected) {
    expect(GroupDescription::normalise($input))->toBe($expected);
})->with([
    // Every break form the wire can carry becomes one `\n` -- the old Mac `\r`, Windows
    // `\r\n`, and the three Unicode separators a paste can introduce.
    'CRLF' => ["a\r\nb", "a\nb"],
    'bare CR' => ["a\rb", "a\nb"],
    'NEL, LS and PS' => ["a\u{0085}b\u{2028}c\u{2029}d", "a\nb\nc\nd"],
    // Two consecutive breaks are a paragraph and survive; three or more fold back to two, so a
    // description cannot be padded into a wall of empty rows.
    'two breaks kept' => ["a\n\nb", "a\n\nb"],
    'four breaks collapsed' => ["a\n\n\n\nb", "a\n\nb"],
    'mixed run collapsed' => ["a\r\n\r\n\r\nb", "a\n\nb"],
    // Contentless in every spelling is null -- the CLEAR, not a rejection. This is the one
    // place `GroupTitle` and `GroupDescription` genuinely disagree.
    'null' => [null, null],
    'empty' => ['', null],
    'whitespace only' => ["  \t \n ", null],
    'zero width only' => ["\u{200B}\u{2060}", null],
    'breaks only' => ["\r\n\r\n", null],
    // NFC before anything else, so the stored bytes are one composition.
    'decomposed' => ["e\u{0301}", "\u{00E9}"],
    // The control strip runs on the break-normalised text and spares tab and line feed by
    // construction -- a multi-line field needs both, and a description pasted out of a table
    // must keep its columns.
    'interior tab kept' => ["a\tb", "a\tb"],
]);

it('rejects at the class what the endpoint hides or cannot express', function (mixed $input, string $rule) {
    expect(fn () => GroupDescription::normalise($input))
        ->toThrow(fn (ApiException $e) => expect($e->fields)->toBe(['description' => [$rule]]));
})->with([
    'a lone NUL' => ["\u{0000}", 'control_characters'],
    'a trailing NUL' => ["Kickoff 6pm\u{0000}", 'control_characters'],
    'an interior NUL' => ["Kickoff\u{0000}6pm", 'control_characters'],
    'an integer' => [42, 'invalid'],
    'invalid UTF-8' => ["Kickoff \xC3\x28 6pm", 'encoding'],
    'over length' => [str_repeat('a', GroupDescription::MAX_CODEPOINTS + 1), 'too_long'],
    // Counted AFTER NFC: 4098 code points on the wire, 2049 in the column.
    'over length once composed' => [str_repeat("e\u{0301}", GroupDescription::MAX_CODEPOINTS + 1), 'too_long'],
]);
