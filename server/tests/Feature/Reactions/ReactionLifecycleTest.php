<?php

declare(strict_types=1);

use App\Actions\Messaging\ReactMessage;
use App\Models\Conversation;
use App\Models\User;
use App\Support\MessageSerialiser;
use Illuminate\Support\Facades\DB;

/* A reaction's life against its message's */

/**
 * A signed-in author in a group, holding one message, with `$reactors` other members who have
 * each set an emoji on it through the action.
 *
 * The action rather than the endpoint for the reactors: four extra `signIn()` round trips
 * would fight the auth limiter to prove nothing this file is about, and the action is the same
 * code the route calls.
 *
 * @return array{token: string, cid: int, message: int, reactors: list<int>}
 */
function reactionLifecycleReacted(int $reactors = 4): array
{
    ['token' => $token, 'user' => $author] = signIn('ravi@example.com', 'ravi_k');

    $conversation = Conversation::factory()->group($author)->withMembers($reactors)->create();
    $cid = (int) $conversation->id;

    $message = (int) send($token, $cid, 'worth reacting to')->assertStatus(201)->json('d.message_id');

    $others = DB::table('participants')
        ->where('conversation_id', $cid)
        ->where('user_id', '<>', $author->id)
        ->orderBy('user_id')
        ->pluck('user_id')
        ->map(fn ($id) => (int) $id)
        ->all();

    $action = app(ReactMessage::class);
    $emoji = ['👍', '❤️', '😂', '😮', '😢', '🙏'];

    foreach ($others as $i => $userId) {
        $action->set($message, $userId, $emoji[$i % count($emoji)]);
    }

    return ['token' => $token, 'cid' => $cid, 'message' => $message, 'reactors' => $others];
}

/** The reactions row for one user on one message, or null. */
function reactionLifecycleRow(int $messageId, int $userId): ?object
{
    return DB::table('reactions')->where('message_id', $messageId)->where('user_id', $userId)->first();
}

/* The tombstone destroys them, at the cost of exactly one revision */

it('destroys four reactions with the body and allocates one rev for all of it', function () {
    ['token' => $ravi, 'cid' => $cid, 'message' => $id, 'reactors' => $reactors] = reactionLifecycleReacted(4);

    expect($reactors)->toHaveCount(4)
        ->and(DB::table('reactions')->where('message_id', $id)->count())->toBe(4);

    $revBefore = (int) DB::table('conversations')->find($cid)->last_rev;

    $this->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")
        ->assertOk()
        ->assertJsonPath('d.rev', $revBefore + 1);

    $message = DB::table('messages')->find($id);

    expect(DB::table('reactions')->where('message_id', $id)->count())->toBe(0)
        ->and($message->deleted_at)->not->toBeNull()
        ->and($message->body)->toBeNull()
        // ONE revision, not five. The delete already allocated one and the removal rides it,
        // so a message with forty reactions costs exactly one.
        ->and((int) DB::table('conversations')->find($cid)->last_rev)->toBe($revBefore + 1)
        ->and((int) $message->rev)->toBe($revBefore + 1);

    // And the serialiser agrees from the other side: `mayCarryReactions()` excludes a
    // tombstone, so there is no state in which a reader observes the tombstone alongside
    // reactions that survived it.
    $columns = MessageSerialiser::COLUMNS;
    $row = DB::selectOne("SELECT {$columns} FROM messages WHERE id = :id", ['id' => $id]);

    expect(MessageSerialiser::one($row))->not->toHaveKey('reactions')
        ->and(MessageSerialiser::one($row)['deleted_at'])->not->toBeNull();
});

it('rolls the reaction removal back with the delete it rode in on', function () {
    ['token' => $ravi, 'message' => $id] = reactionLifecycleReacted(2);

    // Asha never sent this message, so her delete is refused -- and the refusal rolls back a
    // transaction that had already reached the DELETE statement's position in it.
    ['token' => $asha] = signIn('asha@example.com', 'asha');

    $this->withToken($asha)->deleteJson("/api/v1/messages/{$id}")->assertStatus(404);

    expect(DB::table('reactions')->where('message_id', $id)->count())->toBe(2)
        ->and(DB::table('messages')->find($id)->deleted_at)->toBeNull()
        ->and($ravi)->toBeString();
});

/* An edit keeps them, timestamp and all */

it('keeps every reaction through an edit with its created_at untouched', function () {
    ['token' => $ravi, 'message' => $id, 'reactors' => $reactors] = reactionLifecycleReacted(3);

    /*
     * RefreshDatabase wraps the test in one transaction and `now()` is the TRANSACTION
     * timestamp, so every row written during a test shares one value and "unchanged" would be
     * unfalsifiable. Ageing the rows the way real elapsed time would restores the distinction
     * -- `agePriorState()`'s trick, one table over.
     */
    DB::update("UPDATE reactions SET created_at = now() - interval '1 hour' WHERE message_id = :id", ['id' => $id]);

    $before = DB::table('reactions')->where('message_id', $id)
        ->orderBy('user_id')->get()->map(fn (object $row) => (array) $row)->all();

    $this->withToken($ravi)->patchJson("/api/v1/messages/{$id}", ['d' => ['body' => 'worth reacting to!']])
        ->assertOk()
        ->assertJsonPath('d.body', 'worth reacting to!');

    $after = DB::table('reactions')->where('message_id', $id)
        ->orderBy('user_id')->get()->map(fn (object $row) => (array) $row)->all();

    expect($after)->toBe($before)
        ->and($after)->toHaveCount(count($reactors))
        // The `edited_at` marker is the honest disclosure that the text moved under a
        // reaction; discarding the reactions is not.
        ->and(DB::table('messages')->find($id)->edited_at)->not->toBeNull();
});

/* A replace is a new reaction, not an amendment to an old one */

it('refreshes created_at when a reaction is replaced and leaves it alone on a no-op', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');

    react($ravi, $id, '👍')->assertOk();

    DB::update("UPDATE reactions SET created_at = now() - interval '1 hour' WHERE message_id = :id", ['id' => $id]);

    $aged = reactionLifecycleRow($id, $raviId)->created_at;

    // The same emoji again is the short-circuit: no transaction, no write, so the timestamp
    // cannot move.
    react($ravi, $id, '👍')->assertOk();

    expect(reactionLifecycleRow($id, $raviId)->created_at)->toBe($aged);

    // A DIFFERENT emoji is a new reaction rather than an amendment to an old one, and
    // `created_at` is refreshed to say so -- which is what keeps the serialiser's `ORDER BY
    // created_at, user_id` describing the order the reactions currently held were expressed
    // in.
    react($ravi, $id, '❤️')->assertOk();

    $refreshed = reactionLifecycleRow($id, $raviId);

    expect($refreshed->emoji)->toBe('❤️')
        ->and(strtotime((string) $refreshed->created_at))
        ->toBeGreaterThan(strtotime((string) $aged))
        ->and(DB::table('reactions')->count())->toBe(1);
});
