<?php

declare(strict_types=1);

use App\Models\Conversation;
use App\Models\User;
use Illuminate\Support\Facades\DB;

/* A reaction is invisible to the chat list and to the unread count */

/**
 * One user's chat list as the chat list is ordered -- by `last_message_at`, the field a
 * reaction must not touch -- carrying the three denormalised columns beside it, so one
 * snapshot answers both "did anything move" and "did anything change".
 *
 * @return list<array<string, mixed>>
 */
function reactionChatListOf(int $userId): array
{
    return DB::table('conversations as c')
        ->join('participants as p', 'p.conversation_id', '=', 'c.id')
        ->where('p.user_id', $userId)
        ->whereNull('p.left_at')
        ->orderByDesc('c.last_message_at')
        ->orderByDesc('c.id')
        ->get(['c.id', 'c.last_seq', 'c.last_message_at', 'c.last_message_preview', 'c.last_message_sender_id'])
        ->map(fn (object $row) => (array) $row)
        ->all();
}

/** Every column of every participant row, which is where unread is derived from. */
function reactionChatListWatermarks(int $conversationId): array
{
    return DB::table('participants')
        ->where('conversation_id', $conversationId)
        ->orderBy('user_id')
        ->get()
        ->map(fn (object $row) => (array) $row)
        ->all();
}

/* The newest message, and an older one */

it('leaves the chat list untouched when the newest message is reacted to', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    $newest = (int) send($ravi, $cid, 'the newest message')->assertStatus(201)->json('d.message_id');

    // A value no recomputation would produce. If the react transaction ever learns to write
    // the denormalised columns -- even "to the same values" -- this is replaced by the
    // message's own body and the comparison below fails.
    DB::update(
        "UPDATE conversations SET last_message_preview = 'SENTINEL' WHERE id = :id",
        ['id' => $cid],
    );

    $before = reactionChatListOf($raviId);
    $revBefore = (int) DB::table('conversations')->find($cid)->last_rev;

    react($ravi, $newest, '👍')->assertOk();
    react($asha, $newest, '❤️')->assertOk();
    clearReaction($ravi, $newest)->assertOk();

    expect(reactionChatListOf($raviId))
        ->toBe($before, 'a reaction is not an occasion to rewrite the chat list');

    // Not vacuous: the revisions did move, so the conversation genuinely was written to and
    // the columns above survived it.
    expect((int) DB::table('conversations')->find($cid)->last_rev)->toBe($revBefore + 3)
        ->and(DB::table('conversations')->find($cid)->last_message_preview)->toBe('SENTINEL');
});

it('leaves the chat list untouched when an older message is reacted to', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $oldest = (int) send($ravi, $cid, 'the oldest message')->json('d.message_id');
    send($ravi, $cid, 'and the newest one')->assertStatus(201);

    $before = reactionChatListOf($raviId);

    react($ravi, $oldest, '😂')->assertOk();

    // The oldest message now carries the conversation's HIGHEST rev and still renders first,
    // at the position its `seq` dictates. The preview is still the newest message's body, and
    // contains no emoji, marker or wording describing the reaction.
    expect(reactionChatListOf($raviId))->toBe($before)
        ->and(DB::table('conversations')->find($cid)->last_message_preview)->toBe('and the newest one')
        ->and((int) DB::table('messages')->find($oldest)->seq)->toBe(1);
});

/* Forty operations, and one message that is allowed to reorder */

it('reorders no chat list under a burst of forty sets and clears', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $reacting] = pair();

    $raviUser = User::query()->where('username', 'ravi_k')->sole();
    $busy = (int) Conversation::factory()->group($raviUser)->create()->id;
    $quiet = (int) Conversation::factory()->group($raviUser)->create()->id;

    $messages = [];

    for ($i = 1; $i <= 10; $i++) {
        $messages[] = (int) send($ravi, $reacting, "message {$i}")->assertStatus(201)->json('d.message_id');
    }

    /*
     * RefreshDatabase runs the whole test inside one transaction and `now()` is the
     * TRANSACTION timestamp, so every conversation written here shares one `last_message_at`
     * and an ordering assertion would be a coin toss. Ageing the prior state and staggering
     * the three restores what real elapsed time would have produced -- `agePriorState()`'s
     * trick, applied to the one column the chat list sorts by.
     */
    DB::update("UPDATE conversations SET last_message_at = now() - interval '10 hours'");

    foreach ([$reacting => 3, $busy => 2, $quiet => 1] as $id => $hours) {
        DB::update(
            "UPDATE conversations SET last_message_at = now() - interval '{$hours} hours' WHERE id = :id",
            ['id' => $id],
        );
    }

    $before = reactionChatListOf($raviId);
    $reactingBefore = DB::table('conversations')->find($reacting);

    // Ravi also holds a Saved Messages conversation from the moment his profile completed,
    // aged to the back of the list above. The ordering assertions name the three under test;
    // the row-by-row comparison at the end covers the rest.
    $staged = fn (array $list) => array_values(array_filter(
        array_column($list, 'id'),
        fn (int $id) => in_array($id, [$reacting, $busy, $quiet], true),
    ));

    expect($staged($before))->toBe([$quiet, $busy, $reacting]);

    // Forty state-changing operations -- four per message, none of them a no-op, so every one
    // allocates a revision and writes to the conversation row.
    foreach ($messages as $index => $messageId) {
        foreach (['👍', '❤️', '😂'] as $emoji) {
            react($ravi, $messageId, $emoji)->assertOk();
        }

        clearReaction($ravi, $messageId)->assertOk();

        // A real message lands in another conversation midway through the burst. It is the
        // ONLY thing entitled to reorder anything.
        if ($index === 5) {
            send($ravi, $busy, 'meanwhile, elsewhere')->assertStatus(201);
        }
    }

    $after = reactionChatListOf($raviId);
    $reactingAfter = DB::table('conversations')->find($reacting);

    expect((int) $reactingAfter->last_rev)->toBe((int) $reactingBefore->last_rev + 40)
        // All three denormalised fields, byte-identical after forty operations.
        ->and($reactingAfter->last_message_at)->toBe($reactingBefore->last_message_at)
        ->and($reactingAfter->last_message_preview)->toBe($reactingBefore->last_message_preview)
        ->and($reactingAfter->last_message_sender_id)->toBe($reactingBefore->last_message_sender_id)
        ->and((int) $reactingAfter->last_seq)->toBe((int) $reactingBefore->last_seq);

    // The only movement is the one the message caused: `busy` is now newest, and the reacting
    // conversation kept its position relative to `quiet` -- which is determined solely by its
    // own `last_message_at`, which did not change.
    expect($staged($after))->toBe([$busy, $quiet, $reacting]);

    foreach ($after as $row) {
        if ($row['id'] !== $busy) {
            expect($row)->toBe(
                collect($before)->firstWhere('id', $row['id']),
                'no conversation was reordered or rewritten on account of a reaction',
            );
        }
    }
});

it('moves no participant watermark and no unread count', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');

    // Asha reads everything, so her unread count is zero and any movement in either term of
    // `last_seq - last_read_seq` would show up as a non-zero one.
    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 1]])
        ->assertNoContent();

    $before = reactionChatListWatermarks($cid);
    $lastSeqBefore = (int) DB::table('conversations')->find($cid)->last_seq;

    react($asha, $id, '👍')->assertOk();
    react($ravi, $id, '❤️')->assertOk();
    clearReaction($asha, $id)->assertOk();

    // The react transaction touches `conversations` and `reactions` and nothing else: not one
    // participant row is written, by the reactor, by the author or by anyone.
    expect(reactionChatListWatermarks($cid))->toBe($before)
        ->and((int) DB::table('conversations')->find($cid)->last_seq)->toBe($lastSeqBefore);
});
