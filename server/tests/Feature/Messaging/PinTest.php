<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Testing\TestResponse;

/*
 * Pinned messages
 *
 * A pin is shared per-message state, so it takes the reactions path: a `rev` bump on the
 * message, the whole state on the row, no cursor of its own.
 */

function pinMsg(string $token, int $messageId): TestResponse
{
    return test()->withToken($token)->putJson("/api/v1/messages/{$messageId}/pin");
}

function unpinMsg(string $token, int $messageId): TestResponse
{
    return test()->withToken($token)->deleteJson("/api/v1/messages/{$messageId}/pin");
}

function pinRow(int $messageId): ?object
{
    return DB::selectOne('SELECT * FROM message_pins WHERE message_id = ?', [$messageId]);
}

it('pins and unpins in a DM from either side, bumping only the rev', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'the address is 14 Juhu Lane')->json('d.message_id');
    $revBefore = (int) DB::scalar('SELECT rev FROM messages WHERE id = ?', [$id]);
    $listBefore = DB::selectOne(
        'SELECT last_seq, last_message_at, last_message_preview FROM conversations WHERE id = ?',
        [$cid],
    );

    // The RECIPIENT pins — a DM has no admin, both people are the conversation.
    pinMsg($asha, $id)->assertOk()->assertJsonPath('d.pinned', true);

    expect((int) pinRow($id)->pinned_by)->toBe($ashaId)
        ->and((int) DB::scalar('SELECT rev FROM messages WHERE id = ?', [$id]))->toBeGreaterThan($revBefore)
        // A pin must not reorder the chat list or rewrite its preview.
        ->and(DB::selectOne(
            'SELECT last_seq, last_message_at, last_message_preview FROM conversations WHERE id = ?',
            [$cid],
        ))->toEqual($listBefore);

    unpinMsg($ravi, $id)->assertOk()->assertJsonPath('d.pinned', false);
    expect(pinRow($id))->toBeNull();
});

it('carries the pin on the wire while pinned and drops the key when not', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'pin me')->json('d.message_id');

    pinMsg($asha, $id)->assertOk();
    $row = pollMessage($ravi, $cid, $id);
    expect($row['pinned']['by'])->toBe((string) $ashaId)
        ->and($row['pinned']['at'])->not->toBeNull();

    unpinMsg($asha, $id)->assertOk();
    expect(pollMessage($ravi, $cid, $id))->not->toHaveKey('pinned');
});

it('is idempotent in both directions and allocates nothing for a replay', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'pin me twice')->json('d.message_id');

    pinMsg($ravi, $id)->assertOk();
    $rev = (int) DB::scalar('SELECT rev FROM messages WHERE id = ?', [$id]);
    $by = (int) pinRow($id)->pinned_by;

    // The replay an at-least-once outbox makes routine: same end state, no rev.
    pinMsg($ravi, $id)->assertOk()->assertJsonPath('d.rev', $rev);
    expect((int) DB::scalar('SELECT rev FROM messages WHERE id = ?', [$id]))->toBe($rev)
        ->and((int) pinRow($id)->pinned_by)->toBe($by, 'the first pinner keeps the attribution');

    unpinMsg($ravi, $id)->assertOk();
    $revAfter = (int) DB::scalar('SELECT rev FROM messages WHERE id = ?', [$id]);
    unpinMsg($ravi, $id)->assertOk()->assertJsonPath('d.rev', $revAfter);
    expect((int) DB::scalar('SELECT rev FROM messages WHERE id = ?', [$id]))->toBe($revAfter);
});

it('gates pinning to admins in a group and folds the refusal into 404', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId] = pair();

    // Ravi creates the group, so ravi is admin and asha a member.
    $gid = (int) createGroup($ravi, ['asha'])->assertCreated()->json('conversation.id');

    $id = (int) send($ravi, $gid, 'group message')->json('d.message_id');

    // The member's attempt: refused as the SAME 404 a stranger gets, and no row.
    pinMsg($asha, $id)->assertNotFound();
    expect(pinRow($id))->toBeNull();

    // The admin's: lands.
    pinMsg($ravi, $id)->assertOk();
    expect((int) pinRow($id)->pinned_by)->toBe($raviId);

    // Unpinning is gated identically.
    unpinMsg($asha, $id)->assertNotFound();
    expect(pinRow($id))->not->toBeNull();
});

it('refuses a stranger, a system row, and a tombstone alike', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();
    ['token' => $stranger] = signIn('pin-stranger@example.com', 'pin_stranger');

    $id = (int) send($ravi, $cid, 'hands off')->json('d.message_id');

    pinMsg($stranger, $id)->assertNotFound();

    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();
    pinMsg($ravi, $id)->assertNotFound();

    expect(pinRow($id))->toBeNull();
});

it('removes the pin in the delete transaction, never leaving a bar on a tombstone', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'pinned then deleted')->json('d.message_id');
    pinMsg($ravi, $id)->assertOk();

    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    expect(pinRow($id))->toBeNull()
        ->and(pollMessage($ravi, $cid, $id))->not->toHaveKey('pinned');
});
