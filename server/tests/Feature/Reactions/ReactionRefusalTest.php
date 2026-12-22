<?php

declare(strict_types=1);

use App\Actions\Messaging\CreateSystemMessage;
use App\Models\Conversation;
use App\Models\User;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;

/*
 * Every refusal a reaction can produce
 *
 * Four shapes, and the boundaries between them are the whole file:
 *
 * 422 not_reactable a `system` row -- a transcript event with no sender to notify, refused for
 * a set and a clear alike. 410 message_gone a tombstone. NOT folded into the 404: the client's
 * outbox RECONCILES to this one (it drops the optimistic chip the tombstone would have removed
 * anyway) and LOGS a 404, which on a react means a defect or a race.
 */

/**
 * Everything a refused reaction could possibly have written, across every conversation in the
 * database.
 *
 * Snapshot-refuse-snapshot, `groupState()`'s mechanism widened: "a refused request changes
 * nothing" is asserted by comparison rather than by remembering which columns each refusal
 * might have touched. `last_rev` catches a consumed allocation, `updated_at` catches a step 1
 * that committed, the denormalised columns catch a chat-list write, and the reaction rows
 * catch a guarded write that matched when it should not have.
 *
 * @return array<string, mixed>
 */
function reactionRefusalState(): array
{
    return [
        'conversations' => DB::table('conversations')->orderBy('id')->get([
            'id', 'last_seq', 'last_rev', 'updated_at',
            'last_message_at', 'last_message_preview', 'last_message_sender_id',
        ])->map(fn (object $row) => (array) $row)->all(),
        'messages' => DB::table('messages')->orderBy('id')->get([
            'id', 'seq', 'rev', 'type', 'body', 'edited_at', 'deleted_at',
        ])->map(fn (object $row) => (array) $row)->all(),
        'reactions' => DB::table('reactions')->orderBy('message_id')->orderBy('user_id')
            ->get()->map(fn (object $row) => (array) $row)->all(),
    ];
}

/* 422 -- a system message, for a set and for a clear */

it('refuses a set and a clear on a system message, writing nothing', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    send($ravi, $cid, 'hey')->assertStatus(201);

    $system = app(CreateSystemMessage::class)->handle($cid, SystemEvent::memberAdded($raviId, $ashaId));

    $before = reactionRefusalState();
    $recorder = recordBroadcasts();

    foreach ([
        fn () => react($ravi, $system['message_id'], '👍'),
        fn () => clearReaction($ravi, $system['message_id']),
    ] as $attempt) {
        $attempt()
            ->assertStatus(422)
            ->assertJsonPath('error.code', 'validation_failed')
            ->assertJsonPath('error.fields.message_id', ['not_reactable']);
    }

    // A clear against a system row is `null === null` -- the no-op condition exactly -- and
    // must NOT take the fast path. The extra clause in step 0.5 is what sends it into the
    // transaction to be refused under lock.
    expect(reactionRefusalState())->toBe($before)
        ->and($recorder->sent)->toBe([]);
});

/* 410 -- a tombstone, for a set and for a clear */

it('refuses a set and a clear on a tombstone with 410 message_gone, writing nothing', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'doomed')->json('d.message_id');

    react($asha, $id, '❤️')->assertOk();
    $this->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    $before = reactionRefusalState();
    $recorder = recordBroadcasts();

    foreach ([$ravi, $asha] as $token) {
        react($token, $id, '👍')
            ->assertStatus(410)
            ->assertJsonPath('error.code', 'message_gone');

        clearReaction($token, $id)
            ->assertStatus(410)
            ->assertJsonPath('error.code', 'message_gone');
    }

    expect(reactionRefusalState())->toBe($before)
        ->and(DB::table('reactions')->count())->toBe(0)
        ->and(DB::table('messages')->find($id)->deleted_at)->not->toBeNull()
        ->and($recorder->sent)->toBe([]);
});

it('returns one indistinguishable 404 for every reason a reaction can be unauthorised', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $mine = (int) send($ravi, $cid, 'in my dm')->json('d.message_id');

    // A conversation Ravi is not in at all: Mira's own Saved Messages, which is the one
    // conversation she holds the moment her profile completes.
    ['token' => $mira, 'user' => $miraUser] = signIn('mira@example.com', 'mira_v');
    $miraCid = (int) DB::table('participants')->where('user_id', $miraUser->id)->value('conversation_id');
    $elsewhere = (int) send($mira, $miraCid, 'not yours')->json('d.message_id');

    // A group Asha is in and then is not.
    $group = Conversation::factory()->group(
        User::query()->where('username', 'ravi_k')->sole(),
        User::query()->where('username', 'asha')->sole(),
    )->create();

    $inGroup = (int) send($ravi, (int) $group->id, 'while she was here')->json('d.message_id');

    DB::update(
        'UPDATE participants SET left_at = now() WHERE conversation_id = :cid AND user_id = :uid',
        ['cid' => $group->id, 'uid' => DB::table('users')->where('username', 'asha')->value('id')],
    );

    $before = reactionRefusalState();
    $recorder = recordBroadcasts();

    $bodies = [
        // A message that exists, in a conversation the caller is not in.
        'another conversation' => react($ravi, $elsewhere, '👍')->assertStatus(404)->getContent(),
        // A caller who was never a participant of the conversation named.
        'non-participant' => react($mira, $mine, '👍')->assertStatus(404)->getContent(),
        // A caller whose participation has ended.
        'departed member' => react($asha, $inGroup, '👍')->assertStatus(404)->getContent(),
        // No such message at all.
        'nonexistent' => react($ravi, 999999, '👍')->assertStatus(404)->getContent(),
    ];

    // Identical in classification AND in every field: a reply that differed in code, in
    // message or in an absent key would tell a caller which of the four they hit, and three of
    // the four are facts about conversations they are outside of.
    expect(array_unique(array_values($bodies)))->toHaveCount(1)
        ->and(json_decode($bodies['nonexistent'], true)['error']['code'])->toBe('not_found');

    // A clear is refused on the same terms, and is not quietly a 200 on the grounds that the
    // caller holds nothing anyway.
    expect(clearReaction($mira, $mine)->assertStatus(404)->getContent())->toBe($bodies['nonexistent']);

    expect(reactionRefusalState())->toBe($before)
        ->and($recorder->sent)->toBe([]);
});

/*
 * 422 -- the emoji, decided before the message is looked at
 *
 * `EmojiNormaliserTest` pins the character class exhaustively.
 */

it('refuses a malformed emoji with a 422 that consumes nothing', function (mixed $emoji, string $rule) {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');

    $before = reactionRefusalState();
    $recorder = recordBroadcasts();

    $refused = react($ravi, $id, $emoji)
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.emoji', [$rule])
        ->getContent();

    // Byte-identical against a message that does not exist. The emoji rule is a pure function
    // of the caller's own input -- it consults no row, no conversation and no participation --
    // so a response that cannot vary with the message discloses nothing about it. That is what
    // makes running it BEFORE the 404 gate safe, unlike `EditMessage`'s body rule, which
    // depends on the message's own type and would have been a type oracle.
    expect(react($ravi, 999999, $emoji)->assertStatus(422)->getContent())->toBe($refused);

    expect(reactionRefusalState())->toBe($before)
        ->and(DB::table('reactions')->count())->toBe(0)
        ->and($recorder->sent)->toBe([]);
})->with([
    // EMBEDDED, so `TrimStrings` cannot remove it: a chip row broken in the middle is the
    // failure the class exists to prevent.
    'a newline' => ["\u{1F44D}\n\u{1F44D}", 'control_characters'],
    // Not in PHP's trim list, so a trailing one reaches the normaliser intact.
    'a bidi override' => ["\u{1F44D}\u{202E}", 'control_characters'],
    // `ConvertEmptyStringsToNull` turns this into a null before the action sees it, so the
    // rule is `required` on the wire where a direct call says `empty`.
    'the empty string' => ['', 'required'],
    // Everything else that renders as nothing arrives as a null for the same reason -- a lone
    // ZWJ, a no-break space, a zero-width space, a line separator -- so they all take this one
    // refusal too.
    'a lone zero-width joiner' => ["\u{200D}", 'required'],
    'a line separator' => ["\u{2028}", 'required'],
]);

it('lets the framework trim a trailing control character rather than refusing it', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');

    react($ravi, $id, "\u{1F44D}\n")->assertOk();

    expect(DB::table('reactions')->sole()->emoji)->toBe('👍')
        ->and(strlen((string) DB::table('reactions')->sole()->emoji))->toBe(4);
});

it('refuses a sixty-five byte emoji while accepting sixty-four', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');

    $atTheCeiling = str_repeat('👍', 16);

    expect(strlen($atTheCeiling))->toBe(64)
        ->and(strlen($atTheCeiling.'a'))->toBe(65);

    $before = reactionRefusalState();

    react($ravi, $id, $atTheCeiling.'a')
        ->assertStatus(422)
        ->assertJsonPath('error.fields.emoji', ['too_long']);

    expect(reactionRefusalState())->toBe($before);

    // And the bound admits its ceiling: the 64 exists to hold a four-person family with skin
    // tones and a tag-character subdivision flag, so an off-by-one here would 422 somebody's
    // keyboard.
    react($ravi, $id, $atTheCeiling)->assertOk();

    expect(DB::table('reactions')->sole()->emoji)->toBe($atTheCeiling);
});
