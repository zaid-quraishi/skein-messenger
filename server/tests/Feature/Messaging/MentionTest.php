<?php

declare(strict_types=1);

use App\Jobs\FanOutMessage;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;
use Illuminate\Support\Str;

/* Mentions: resolution at send, re-resolution at edit */

function mentionRows(int $messageId): array
{
    return array_map(
        static fn (object $row) => (int) $row->user_id,
        DB::select('SELECT user_id FROM message_mentions WHERE message_id = ? ORDER BY user_id', [$messageId]),
    );
}

/** The serialised row as a reader receives it, reusing the poll file's sync reader. */
function mentionMessage(string $token, int $cid, int $messageId): ?array
{
    return pollMessage($token, $cid, $messageId);
}

it('resolves a handle to the participant it names', function () {
    ['ravi' => $ravi, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'ping @asha are you seeing this?')->json('d.message_id');

    expect(mentionRows($id))->toBe([$ashaId]);
});

it('carries the resolved ids on the wire, absent when there are none', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $mentioning = (int) send($ravi, $cid, 'ping @asha')->json('d.message_id');
    $plain = (int) send($ravi, $cid, 'no handles here')->json('d.message_id');

    $row = mentionMessage($asha, $cid, $mentioning);
    expect($row['mentions'])->toBe([(string) $ashaId]);

    // Absent, not null and not [] — the shape every sibling on this wire uses.
    expect(mentionMessage($asha, $cid, $plain))->not->toHaveKey('mentions');
});

it('resolves case-insensitively, once per user, in any position', function () {
    ['ravi' => $ravi, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, '@Asha and again @ASHA and once more @asha')->json('d.message_id');

    // citext uniqueness is the identity rule; three spellings are one person, one row.
    expect(mentionRows($id))->toBe([$ashaId]);
});

it('does not resolve a user who exists but is not a participant', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();
    // A real account, provably resolvable anywhere else.
    signIn('lila@example.com', 'lila');

    $id = (int) send($ravi, $cid, 'ask @lila about it')->json('d.message_id');

    // The security property: the run stays literal text, no row records the probe, and the
    // response is byte-identical to naming a username that never existed.
    expect(mentionRows($id))->toBe([]);
});

it('does not resolve a username that exists nowhere', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'ask @nobody_here about it')->json('d.message_id');

    expect(mentionRows($id))->toBe([]);
});

it('does not read an email tail or a malformed run as a mention', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    // `asha@asha` (a preceding word char), `@@asha` (a doubled sigil), `@as` (too short): each
    // is text, none is a candidate.
    $id = (int) send($ravi, $cid, 'mail asha@asha or @@asha or @as')->json('d.message_id');

    expect(mentionRows($id))->toBe([]);
});

it('re-resolves on edit in both directions and never re-notifies', function () {
    Queue::fake();

    ['ravi' => $ravi, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hello nobody')->json('d.message_id');
    expect(mentionRows($id))->toBe([]);

    // The edit ADDS a mention…
    test()->withToken($ravi)->patchJson("/api/v1/messages/{$id}", ['d' => ['body' => 'hello @asha']])
        ->assertOk();
    expect(mentionRows($id))->toBe([$ashaId]);

    // …and a second edit REMOVES it: the set follows the body, not a high-water mark.
    test()->withToken($ravi)->patchJson("/api/v1/messages/{$id}", ['d' => ['body' => 'hello again nobody']])
        ->assertOk();
    expect(mentionRows($id))->toBe([]);

    // An edit is not an arrival: the send queued its fan-out, the two edits queued none.
    Queue::assertPushed(FanOutMessage::class, 1);
});

it('drops the mentions from the wire when the message is tombstoned', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'ping @asha')->json('d.message_id');
    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    // The tombstone's body is gone and its mentions go with it — the reactions rule.
    expect(mentionMessage($asha, $cid, $id))->not->toHaveKey('mentions');
});

it('ignores handles inside a poll question', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    // A question naming a handle is a question, not a summons (the send path's rule).
    $id = (int) pollSend($ravi, $cid, 'should @asha bring chai?')->json('d.message_id');

    expect(mentionRows($id))->toBe([]);
});

it('keeps mentions out of the dedupe replay path', function () {
    ['ravi' => $ravi, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $clientId = (string) Str::uuid();
    $first = send($ravi, $cid, 'ping @asha', $clientId);
    $second = send($ravi, $cid, 'ping @asha', $clientId);

    $first->assertCreated();
    $second->assertOk();

    // One message, one resolution — the probe returned the original ack and wrote nothing.
    expect(mentionRows((int) $first->json('d.message_id')))->toBe([$ashaId]);
    expect((int) DB::scalar('SELECT count(*) FROM message_mentions'))->toBe(1);
});
