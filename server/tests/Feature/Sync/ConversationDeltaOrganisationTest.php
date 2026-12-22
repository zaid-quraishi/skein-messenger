<?php

declare(strict_types=1);

use Illuminate\Support\Arr;
use Illuminate\Support\Facades\DB;

const PRE_ORGANISATION_CONVERSATION_KEYS = [
    'id', 'type', 'title', 'avatar_url', 'disappear_seconds', 'last_seq', 'last_rev', 'last_message_at',
    'last_message_preview', 'last_message_sender_id', 'unread_count', 'pinned',
    'muted_until', 'member_count', 'min_read_seq', 'min_delivered_seq', 'participants',
];

/*
 * The three helpers below are named for this file rather than for what they do, for the reason
 * `tests/Pest.php` states about `searchApi`: a helper declared in a test file is visible only
 * to files loaded into the same process, which is every file in a serial run and an arbitrary
 * subset under `--parallel`. A bare `organisationFolder()` here and another in the folder-CRUD
 * suite is exactly the collision that turns a parallel run into a fatal redeclaration nobody
 * can reproduce serially. Nothing here is declared in `Pest.php` either: no other suite needs
 * it, and the setters that will replace it are Group 2's.
 */

/**
 * A folder, written directly. Group 2 owns `CreateFolder`; this group owns only what the delta
 * does with the rows once they exist -- which also keeps these assertions independent of how
 * the setters end up spelling their statements.
 */
function organisationFolder(int $userId, string $name, int $position): int
{
    return (int) DB::table('folders')->insertGetId([
        'user_id' => $userId,
        'name' => $name,
        'position' => $position,
    ]);
}

/**
 * The requester's own participant state on one conversation, written directly. `updated_at`
 * moves because that is condition (1) of the delta -- without it a cursor-bearing poll would
 * not return the row at all.
 */
function organisationState(int $conversationId, int $userId, ?int $folderId, ?string $archivedAt): void
{
    DB::table('participants')
        ->where('conversation_id', $conversationId)
        ->where('user_id', $userId)
        ->update(['folder_id' => $folderId, 'archived_at' => $archivedAt, 'updated_at' => now()]);
}

/**
 * Unread is arithmetic over `seq`, so a badge can be arranged without a single message row.
 * Declared here rather than reused from `Feature/Conversations/ConversationDeltaTest.php`,
 * which declares its own: that one is only in scope for files loaded into the same process.
 */
function organisationCounters(int $conversationId, int $userId, int $lastSeq, int $lastReadSeq): void
{
    DB::update(
        'UPDATE conversations SET last_seq = :seq, last_rev = :rev, updated_at = now() WHERE id = :cid',
        ['seq' => $lastSeq, 'rev' => $lastSeq, 'cid' => $conversationId],
    );

    DB::update(
        'UPDATE participants SET last_read_seq = :read WHERE conversation_id = :cid AND user_id = :uid',
        ['read' => $lastReadSeq, 'cid' => $conversationId, 'uid' => $userId],
    );
}

it('carries folder_id and archived_at on the row, null when unset rather than absent', function () {
    ['ravi' => $ravi, 'cid' => $cid, 'ravi_id' => $raviId] = pair();

    $row = conversationIn(delta($ravi), $cid);

    // Absent and null are the same JSON to a lenient parser and different states to a strict
    // one, so "present and null" is asserted as presence FIRST.
    expect($row)->toHaveKey('folder_id')
        ->and($row)->toHaveKey('archived_at')
        ->and($row['folder_id'])->toBeNull()
        ->and($row['archived_at'])->toBeNull();

    // Beside `pinned` and `muted_until`, on the same row: they are one block of
    // requester-scoped participant state, and the position is the assertion.
    $keys = array_keys($row);

    expect(array_slice($keys, array_search('pinned', $keys, true), 5))
        ->toBe(['pinned', 'muted_until', 'folder_id', 'archived_at', 'marked_unread']);

    $folder = organisationFolder($raviId, 'Work', 1);
    organisationState($cid, $raviId, $folder, '2026-08-12 09:30:15.250+00');

    $row = conversationIn(delta($ravi), $cid);

    expect($row['folder_id'])->toBe($folder)
        ->and($row['folder_id'])->toBeInt()
        ->and($row['archived_at'])->toBe('2026-08-12T09:30:15.250Z');
});

it('leaves a group row otherwise byte-identical to the pre-change shape', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    signIn('asha@example.com', 'asha');
    signIn('bo@example.com', 'bo_carter');

    $cid = (int) createGroup($ravi, ['asha', 'bo_carter'])->assertStatus(201)->json('conversation.id');

    $before = conversationIn(delta($ravi), $cid);

    // The diff: strip the additive keys and what remains is the pre-change row, key for key
    // and in order. Nothing moved, nothing was renamed, nothing was dropped -- and a key
    // inserted before a pre-change one fails here.
    expect(array_keys(Arr::except($before, ['folder_id', 'archived_at', 'members_can_send', 'members_can_edit_info', 'marked_unread'])))
        ->toBe(PRE_ORGANISATION_CONVERSATION_KEYS);

    // The group snapshot is untouched: still the requester's own row alone, still the three
    // scalars standing in for the rest.
    expect($before['participants'])->toHaveCount(1)
        ->and($before['participants'][0]['user_id'])->toBe((int) $raviUser->id)
        ->and($before['member_count'])->toBe(3);

    $participantKeys = array_keys($before['participants'][0]);

    // Setting either field changes those two values and NOTHING else -- asserted by comparing
    // the whole row rather than by naming the fields that must not have moved.
    organisationState($cid, (int) $raviUser->id, organisationFolder((int) $raviUser->id, 'Sport', 1), now()->toDateTimeString());

    $after = conversationIn(delta($ravi), $cid);

    expect(Arr::except($after, ['folder_id', 'archived_at']))
        ->toBe(Arr::except($before, ['folder_id', 'archived_at']))
        ->and($after['folder_id'])->not->toBeNull()
        ->and($after['archived_at'])->not->toBeNull()
        // `participants[]` is unchanged in shape as well as in content.
        ->and(array_keys($after['participants'][0]))->toBe($participantKeys);
});

it('carries an identical folders array on an empty page and on a has_more page', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');
    ['user' => $bo] = signIn('bo@example.com', 'bo_carter');

    foreach ([$asha, $bo] as $peer) {
        $this->withToken($ravi)->postJson('/api/v1/conversations', ['peer_user_id' => $peer->id])->assertOk();
    }

    $work = organisationFolder((int) $raviUser->id, 'Work', 1);
    $family = organisationFolder((int) $raviUser->id, 'Family', 2);

    $expected = [
        ['id' => $work, 'name' => 'Work', 'position' => 1],
        ['id' => $family, 'name' => 'Family', 'position' => 2],
    ];

    // A truncated page. Saved Messages rides along, so a limit of 1 against three
    // conversations is comfortably `has_more`.
    $truncated = delta($ravi, ['limit' => 1]);

    expect($truncated['has_more'])->toBeTrue()
        ->and($truncated['folders'])->toBe($expected);

    // An empty page -- the case the size arithmetic flatters least, and the one where a
    // conditional array would be most tempting.
    $empty = delta($ravi, ['since' => now()->addMinute()->toIso8601ZuluString('millisecond')]);

    expect($empty['conversations'])->toBe([])
        ->and($empty['folders'])->toBe($expected)
        // Identical on every page of one poll: the client's replace is idempotent precisely
        // because it is handed the same complete set each time.
        ->and($empty['folders'])->toBe($truncated['folders'])
        ->and(delta($ravi)['folders'])->toBe($expected);
});

it('orders folders by position then id', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    $third = organisationFolder((int) $raviUser->id, 'Later', 9);
    $tiedA = organisationFolder((int) $raviUser->id, 'Alpha', 2);
    $first = organisationFolder((int) $raviUser->id, 'First', 1);
    $tiedB = organisationFolder((int) $raviUser->id, 'Beta', 2);

    expect(array_column(delta($ravi)['folders'], 'id'))->toBe([$first, $tiedA, $tiedB, $third]);
});

it('never carries one user folders, folder_id or archived_at to another', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid, 'ravi_id' => $raviId, 'asha_id' => $ashaId] = pair();

    $folder = organisationFolder($raviId, 'Private', 1);
    organisationState($cid, $raviId, $folder, now()->toDateTimeString());

    $mine = conversationIn(delta($ravi), $cid);
    $theirs = conversationIn(delta($asha), $cid);

    // One conversation, two participants, two different answers -- and that is not divergence:
    // the fields are scoped by the `p.user_id = :me` join that scopes `pinned`, so the other
    // participant's state is unreachable rather than filtered.
    expect($mine['folder_id'])->toBe($folder)
        ->and($mine['archived_at'])->not->toBeNull()
        ->and($theirs['folder_id'])->toBeNull()
        ->and($theirs['archived_at'])->toBeNull();

    // Asha's envelope names no folder of Ravi's -- not the id, not the name.
    expect(delta($asha)['folders'])->toBe([])
        ->and(json_encode(delta($asha)))->not->toContain('Private');

    // And the isolation is symmetric rather than a property of who owns rows.
    $hers = organisationFolder($ashaId, 'Hers', 1);

    expect(array_column(delta($asha)['folders'], 'id'))->toBe([$hers])
        ->and(array_column(delta($ravi)['folders'], 'id'))->toBe([$folder]);
});

it('drops a deleted folder from the next envelope and nulls the conversations that named it', function () {
    ['ravi' => $ravi, 'cid' => $cid, 'ravi_id' => $raviId] = pair();

    $doomed = organisationFolder($raviId, 'Doomed', 1);
    $kept = organisationFolder($raviId, 'Kept', 2);

    organisationState($cid, $raviId, $doomed, null);

    expect(conversationIn(delta($ravi), $cid)['folder_id'])->toBe($doomed);

    DB::table('folders')->where('id', $doomed)->delete();

    $payload = delta($ravi);

    // There is no `removed_folders` key and nothing needs one: the folder is gone because it
    // is not in the array, which is what makes the client's whole-table replace legal.
    expect($payload)->not->toHaveKey('removed_folders')
        ->and(array_column($payload['folders'], 'id'))->toBe([$kept])
        // `ON DELETE SET NULL` did the clearing, in the deletion itself.
        ->and(conversationIn($payload, $cid)['folder_id'])->toBeNull()
        // The participant row survived the folder, which is the whole reason the constraint is
        // SET NULL and not CASCADE.
        ->and(DB::table('participants')->where('conversation_id', $cid)->where('user_id', $raviId)->count())
        ->toBe(1);
});

it('converges a device offline across several changes from one delta, with no replay', function () {
    ['ravi' => $ravi, 'cid' => $cid, 'ravi_id' => $raviId] = pair();

    $cursor = agePriorState();

    expect(delta($ravi, ['since' => $cursor])['conversations'])->toBe([]);

    // Several changes to the assignment, the archive marker and the folder set, in the order a
    // person would actually make them on another device.
    $work = organisationFolder($raviId, 'Work', 1);
    $scratch = organisationFolder($raviId, 'Scratch', 2);

    organisationState($cid, $raviId, $work, null);
    organisationState($cid, $raviId, $scratch, now()->toDateTimeString());
    organisationState($cid, $raviId, $scratch, null);

    DB::table('folders')->where('id', $scratch)->delete();

    $final = organisationFolder($raviId, 'Errands', 3);

    organisationState($cid, $raviId, $final, '2026-08-12T11:00:00.000+00');

    $payload = delta($ravi, ['since' => $cursor]);

    // One row, current state. The delta carries state and not a log, so the intermediate
    // assignments are never replayed -- and never even represented.
    expect(array_filter($payload['conversations'], fn (array $c) => $c['id'] === $cid))->toHaveCount(1);

    $row = conversationIn($payload, $cid);

    expect($row['folder_id'])->toBe($final)
        ->and($row['archived_at'])->toBe('2026-08-12T11:00:00.000Z')
        ->and(array_column($payload['folders'], 'name'))->toBe(['Work', 'Errands'])
        // The deleted folder is not mentioned anywhere, in any form.
        ->and(array_column($payload['folders'], 'id'))->not->toContain($scratch);

    // Applying the same response twice is applying it once: the array is complete and the row
    // carries current values, so a repeat is a no-op by construction.
    expect(delta($ravi, ['since' => $cursor])['folders'])->toBe($payload['folders'])
        ->and(conversationIn(delta($ravi, ['since' => $cursor]), $cid)['folder_id'])->toBe($final);
});

it('keeps the always-included array inside the size arithmetic that justifies it', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    $body = fn (): int => strlen((string) $this->withToken($ravi)
        ->getJson('/api/v1/conversations')->assertOk()->getContent());

    $baseline = $body();

    foreach (['Personal', 'Business', 'Projects', 'Archived'] as $i => $name) {
        organisationFolder((int) $raviUser->id, $name, $i + 1);
    }

    $realistic = $body() - $baseline;

    expect($realistic)->toBeLessThanOrEqual(200);

    DB::table('folders')->where('user_id', $raviUser->id)->delete();

    foreach (range(1, 20) as $position) {
        organisationFolder((int) $raviUser->id, str_repeat('я', 50), $position);
    }

    $worst = $body() - $baseline;

    expect(delta($ravi)['folders'])->toHaveCount(20)
        ->and($worst)->toBeLessThan(6900)
        ->and($worst)->toBeGreaterThan(6000)
        ->and(intdiv($worst, 20))->toBeLessThan(360);
});

it('keeps archived conversations out of the badge, as it keeps muted ones', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) $this->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $asha->id])
        ->json('conversation.id');

    organisationCounters($cid, (int) $raviUser->id, lastSeq: 6, lastReadSeq: 0);

    expect(delta($ravi)['badge'])->toBe(6);

    organisationState($cid, (int) $raviUser->id, null, now()->toDateTimeString());

    $payload = delta($ravi);

    expect($payload['badge'])->toBe(0)
        ->and(conversationIn($payload, $cid)['unread_count'])->toBe(6)
        ->and(conversationIn($payload, $cid)['archived_at'])->not->toBeNull();

    // Unarchived, the count returns to the badge; muting still silences it.
    organisationState($cid, (int) $raviUser->id, null, null);

    expect(delta($ravi)['badge'])->toBe(6);

    DB::table('participants')->where('conversation_id', $cid)->where('user_id', $raviUser->id)
        ->update(['muted_until' => now()->addDay()]);

    expect(delta($ravi)['badge'])->toBe(0);
});
