<?php

declare(strict_types=1);

use App\Actions\Messaging\ReactMessage;
use Illuminate\Support\Facades\DB;

/*
 * The react transaction, end to end over HTTP
 *
 * `ReactionSchemaTest` proves the storage engine enforces one row per user per message. This
 * file proves `ReactMessage` never asks it to do anything else: a set replaces, a clear
 * deletes, and both ride the conversation's `rev` counter without touching a single thing an
 * edit would touch.
 *
 * `react()` and `clearReaction()` live in tests/Pest.php -- five files need them.
 */

/**
 * Everything a reaction MUST NOT change about the message it is attached to.
 *
 * Snapshot-refuse-snapshot rather than a list of columns remembered per assertion, which is
 * `groupState()`'s argument one table over: the point is that the react transaction's only
 * write to `messages` is `SET rev = :rev`, and naming every other column is how a future
 * statement that widened it is caught.
 *
 * @return array<string, mixed>
 */
function reactMessageIdentity(int $messageId): array
{
    return (array) DB::table('messages')->where('id', $messageId)->select(
        'seq', 'type', 'body', 'created_at', 'edited_at', 'deleted_at',
        'sender_id', 'sender_device_id', 'client_id', 'conversation_id', 'parent_message_id',
    )->first();
}

/** @return list<array{user_id: string, emoji: string}> */
function reactMessageStoredRows(int $messageId): array
{
    return DB::table('reactions')
        ->where('message_id', $messageId)
        ->orderBy('created_at')
        ->orderBy('user_id')
        ->get(['user_id', 'emoji'])
        ->map(fn (object $row) => ['user_id' => (string) $row->user_id, 'emoji' => $row->emoji])
        ->all();
}

/* The end state a set and a clear each name */

it('creates exactly one row for a first set and answers with the list', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->assertStatus(201)->json('d.message_id');

    $response = react($ravi, $id, '👍')->assertOk();

    expect($response->json('t'))->toBe('msg.react')
        ->and($response->json('cid'))->toBe((string) $cid)
        ->and($response->json('d.message_id'))->toBe($id)
        ->and($response->json('d.rev'))->toBe(2)
        ->and($response->json('d.reactions'))->toBe([['user_id' => (string) $raviId, 'emoji' => '👍']])
        ->and($response->json('d'))->not->toHaveKey('seq');

    expect(DB::table('reactions')->count())->toBe(1)
        ->and(reactMessageStoredRows($id))->toBe([['user_id' => (string) $raviId, 'emoji' => '👍']]);
});

it('replaces a different emoji rather than accumulating beside it', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');

    react($ravi, $id, '👍')->assertOk();
    $response = react($ravi, $id, '❤️')->assertOk();

    expect(reactMessageStoredRows($id))->toBe([['user_id' => (string) $raviId, 'emoji' => '❤️']])
        ->and($response->json('d.reactions'))->toBe([['user_id' => (string) $raviId, 'emoji' => '❤️']]);

    // Not retained anywhere and not retrievable: the replace is one `ON CONFLICT DO UPDATE`,
    // never an insert beside the old row, so there is no history table, no soft-deleted row
    // and no second value to find.
    expect(DB::table('reactions')->where('emoji', '👍')->count())->toBe(0)
        ->and(DB::table('reactions')->count())->toBe(1);
});

it('removes the row on a clear and reports an empty list', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');

    react($ravi, $id, '👍')->assertOk();

    $response = clearReaction($ravi, $id)->assertOk();

    // Present and EMPTY on this body, where a message ROW would omit the key: "I cleared mine
    // and now there are none" is a state the caller must be able to render.
    expect($response->json('d.reactions'))->toBe([])
        ->and(DB::table('reactions')->count())->toBe(0);
});

it('lets two users hold two independent rows and clears one without the other', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');

    react($ravi, $id, '👍')->assertOk();
    $second = react($asha, $id, '❤️')->assertOk();

    expect($second->json('d.reactions'))->toBe([
        ['user_id' => (string) $raviId, 'emoji' => '👍'],
        ['user_id' => (string) $ashaId, 'emoji' => '❤️'],
    ]);

    $cleared = clearReaction($ravi, $id)->assertOk();

    expect($cleared->json('d.reactions'))->toBe([['user_id' => (string) $ashaId, 'emoji' => '❤️']])
        ->and(reactMessageStoredRows($id))->toBe([['user_id' => (string) $ashaId, 'emoji' => '❤️']]);
});

it('lets a user react to their own message', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'mine')->json('d.message_id');

    // There is no self-reaction prohibition. What a self-reaction must not do is wake anybody,
    // which `ReactionPushTest` asserts.
    react($ravi, $id, '🙏')->assertOk();

    expect((int) DB::table('messages')->find($id)->sender_id)->toBe($raviId)
        ->and(reactMessageStoredRows($id))->toBe([['user_id' => (string) $raviId, 'emoji' => '🙏']]);
});

/* The revision, and the counters a react must leave alone */

it('allocates the conversation next rev onto the message, moving no seq', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');
    send($ravi, $cid, 'and another')->assertStatus(201);

    $before = DB::table('conversations')->find($cid);

    expect((int) $before->last_seq)->toBe(2)->and((int) $before->last_rev)->toBe(2);

    react($ravi, $id, '👍')->assertOk()->assertJsonPath('d.rev', 3);

    $after = DB::table('conversations')->find($cid);
    $message = DB::table('messages')->find($id);

    expect((int) $after->last_rev)->toBe(3)
        ->and((int) $message->rev)->toBe(3)
        // The message the reaction is attached to is the OLDEST of the two and now carries the
        // conversation's highest `rev`. Its position is its `seq`, which did not move.
        ->and((int) $message->seq)->toBe(1)
        ->and((int) $after->last_seq)->toBe(2);

    // And a clear allocates one exactly as a set does -- not a special case, not free, and not
    // batched with anything.
    clearReaction($ravi, $id)->assertOk()->assertJsonPath('d.rev', 4);

    expect((int) DB::table('conversations')->find($cid)->last_rev)->toBe(4)
        ->and((int) DB::table('messages')->find($id)->rev)->toBe(4)
        ->and((int) DB::table('conversations')->find($cid)->last_seq)->toBe(2)
        ->and((int) DB::table('messages')->find($id)->seq)->toBe(1);
});

it('leaves every other column of the message untouched by a set and by a clear', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'the message says what it always said')->json('d.message_id');

    $before = reactMessageIdentity($id);

    react($ravi, $id, '👍')->assertOk();

    expect(reactMessageIdentity($id))->toBe($before, 'a set is not an edit');

    react($asha, $id, '😂')->assertOk();
    clearReaction($ravi, $id)->assertOk();

    expect(reactMessageIdentity($id))->toBe($before, 'nor is a clear')
        // In particular it is not marked as edited, which is the one field a reader would take
        // as "the text moved".
        ->and(DB::table('messages')->find($id)->edited_at)->toBeNull()
        ->and(DB::table('messages')->find($id)->body)->toBe('the message says what it always said');
});

/*
 * The two entry points are two operations
 *
 * Asserted against the action rather than the routes, because the claim is about the
 * interface: there is no value a caller can pass to `set()` that means "clear", and `clear()`
 * takes no emoji at all, so no operation exists whose effect depends on the state the server
 * finds.
 */

it('offers no operation whose meaning depends on the state the server holds', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');
    $action = app(ReactMessage::class);

    // `set()` takes an emoji and `clear()` takes none: the two are not one method with a
    // nullable argument, which is what makes "a payload that lost its emoji key" a 422 rather
    // than a destructive operation.
    expect((new ReflectionMethod($action, 'set'))->getNumberOfParameters())->toBe(3)
        ->and((new ReflectionMethod($action, 'clear'))->getNumberOfParameters())->toBe(2);

    // Applied twice, the same set is the same end state -- never a toggle.
    foreach ([1, 2] as $ignored) {
        $action->set($id, $raviId, '👍');
        expect(reactMessageStoredRows($id))->toBe([['user_id' => (string) $raviId, 'emoji' => '👍']]);
    }

    foreach ([1, 2] as $ignored) {
        $action->clear($id, $raviId);
        expect(reactMessageStoredRows($id))->toBe([]);
    }
});
