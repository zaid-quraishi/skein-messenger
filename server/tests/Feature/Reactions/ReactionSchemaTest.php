<?php

declare(strict_types=1);

use App\Models\Message;
use App\Models\Reaction;
use App\Models\User;
use Illuminate\Database\QueryException;
use Illuminate\Support\Facades\DB;

/** The sequences the 64-byte bound exists to admit. */
const REACTION_FAMILY_SKIN_TONED = "\u{1F468}\u{1F3FB}\u{200D}\u{1F469}\u{1F3FD}\u{200D}\u{1F467}\u{1F3FF}\u{200D}\u{1F466}\u{1F3FC}";

/** 🏴󠁧󠁢󠁳󠁣󠁴󠁿 -- U+1F3F4 plus the tag characters "gbsct" and the U+E007F terminator. */
const REACTION_FLAG_SUBDIVISION = "\u{1F3F4}\u{E0067}\u{E0062}\u{E0073}\u{E0063}\u{E0074}\u{E007F}";

const REACTION_FLAG_SUBDIVISION_LONG = "\u{1F3F4}\u{E0067}\u{E0062}\u{E0073}\u{E0063}\u{E0074}\u{E0061}\u{E007F}";

/** @return array{message: Message, user: User} */
function reactionSchemaSubject(): array
{
    $message = Message::factory()->create();

    return ['message' => $message, 'user' => User::factory()->create()];
}

function insertReactionRow(int $messageId, int $userId, string $emoji): void
{
    DB::transaction(fn () => DB::table('reactions')->insert([
        'message_id' => $messageId,
        'user_id' => $userId,
        'emoji' => $emoji,
    ]));
}

/* reactions_pkey -- one reaction per user per message */

it('refuses a second reaction from one user on one message', function () {
    ['message' => $message, 'user' => $user] = reactionSchemaSubject();

    insertReactionRow((int) $message->id, (int) $user->id, '👍');

    expect(fn () => insertReactionRow((int) $message->id, (int) $user->id, '❤️'))
        ->toThrow(QueryException::class, 'reactions_pkey');

    expect(DB::table('reactions')->count())->toBe(1);
    expect(DB::table('reactions')->sole()->emoji)
        ->toBe('👍', 'the loser of the race changes nothing; a REPLACE is ON CONFLICT DO UPDATE, not a second insert');
});

it('lets two users hold two independent reactions on one message', function () {
    ['message' => $message, 'user' => $ravi] = reactionSchemaSubject();
    $asha = User::factory()->create();

    insertReactionRow((int) $message->id, (int) $ravi->id, '👍');
    insertReactionRow((int) $message->id, (int) $asha->id, '❤️');

    expect(DB::table('reactions')->where('message_id', $message->id)->count())->toBe(2);
});

it('lets one user hold a reaction on each of two messages', function () {
    ['message' => $first, 'user' => $user] = reactionSchemaSubject();
    $second = Message::factory()->create();

    insertReactionRow((int) $first->id, (int) $user->id, '👍');
    insertReactionRow((int) $second->id, (int) $user->id, '👍');

    // The key is the PAIR: neither column alone constrains anything, which is what makes
    // (message_id, user_id) and not (user_id, message_id) purely a question of which query
    // gets the index range scan.
    expect(DB::table('reactions')->where('user_id', $user->id)->count())->toBe(2);
});

it('accepts an emoji of exactly 64 bytes and refuses one of 65', function () {
    ['message' => $message, 'user' => $user] = reactionSchemaSubject();

    $atTheCeiling = str_repeat('👍', 16);      // 16 x 4 bytes
    expect(strlen($atTheCeiling))->toBe(64);

    insertReactionRow((int) $message->id, (int) $user->id, $atTheCeiling);
    expect(strlen((string) DB::table('reactions')->sole()->emoji))
        ->toBe(64, 'never truncated: an over-length value is refused, never stored short');

    $over = $atTheCeiling.'a';
    expect(strlen($over))->toBe(65);

    expect(fn () => insertReactionRow((int) $message->id, (int) User::factory()->create()->id, $over))
        ->toThrow(QueryException::class, 'reactions_emoji_bounded');

    expect(DB::table('reactions')->count())->toBe(1);
});

it('refuses an empty emoji', function () {
    ['message' => $message, 'user' => $user] = reactionSchemaSubject();

    expect(fn () => insertReactionRow((int) $message->id, (int) $user->id, ''))
        ->toThrow(QueryException::class, 'reactions_emoji_bounded');

    expect(DB::table('reactions')->count())->toBe(0);
});

it('admits the long sequences the 64-byte bound was chosen for', function (string $emoji, int $bytes) {
    ['message' => $message, 'user' => $user] = reactionSchemaSubject();

    expect(strlen($emoji))->toBe($bytes);

    insertReactionRow((int) $message->id, (int) $user->id, $emoji);

    expect(DB::table('reactions')->sole()->emoji)->toBe($emoji);
})->with([
    'four-person family with skin tones' => [REACTION_FAMILY_SKIN_TONED, 41],
    'tag-character subdivision flag' => [REACTION_FLAG_SUBDIVISION, 28],
    'tag-character flag, six-letter code' => [REACTION_FLAG_SUBDIVISION_LONG, 32],
]);

/*
 * ON DELETE RESTRICT -- an alarm, not a cascade
 *
 * A message row is never hard-deleted (a delete is a tombstone that keeps its seq), so a
 * cascade here could only ever fire as a symptom of something that must not happen. RESTRICT
 * turns that into an error rather than silent data loss. The reactions of a message that IS
 * tombstoned are removed explicitly, inside the delete transaction -- a content destruction,
 * not a cascade.
 */

it('refuses a message hard-delete rather than cascading to its reactions', function () {
    ['message' => $message, 'user' => $user] = reactionSchemaSubject();

    insertReactionRow((int) $message->id, (int) $user->id, '👍');

    expect(fn () => DB::transaction(fn () => DB::table('messages')->where('id', $message->id)->delete()))
        ->toThrow(QueryException::class, 'reactions_message_id_fkey');

    expect(DB::table('messages')->where('id', $message->id)->count())->toBe(1);
    expect(DB::table('reactions')->count())->toBe(1);
});

/* The columns that must not exist */

it('has no id column and no updated_at column', function () {
    // ORDER BY ordinal_position: information_schema makes no promise about row order, so
    // without it the last assertion below is a coin toss.
    $columns = collect(DB::select(
        'SELECT column_name FROM information_schema.columns WHERE table_name = ? ORDER BY ordinal_position',
        ['reactions'],
    ))->pluck('column_name');

    // The natural key is complete. A surrogate id would be a second identity for a row that
    // already has one.
    expect($columns)->not->toContain('id');

    // Every mutation is terminal -- set once, replace, or delete -- and a re-react refreshes
    // `created_at`, so a second timestamp would carry no information the first does not.
    expect($columns)->not->toContain('updated_at');

    expect($columns->all())->toBe(['message_id', 'user_id', 'emoji', 'created_at']);
});

it('writes a row through the factory without an id or an updated_at', function () {
    $message = Message::factory()->create();
    $user = User::factory()->create();

    $reaction = Reaction::factory()->forMessage($message)->by($user)->withEmoji(REACTION_FAMILY_SKIN_TONED)->create();

    expect($reaction->message_id)->toBe((int) $message->id)
        ->and($reaction->user_id)->toBe((int) $user->id)
        ->and($reaction->emoji)->toBe(REACTION_FAMILY_SKIN_TONED)
        ->and($reaction->created_at)->not->toBeNull();

    expect(DB::table('reactions')->count())->toBe(1);
});
