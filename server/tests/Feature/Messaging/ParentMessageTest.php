<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Testing\TestResponse;

/*
 * The reply's parent
 *
 * A reply IS a message. It allocates both counters, occupies a `seq`, and differs from any
 * other send by one column.
 */

/**
 * A send carrying `parent_message_id` in the envelope's `d`, which is where the controller
 * reads it from.
 */
function parentMessageSend(string $token, int $cid, string $body, mixed $parent): TestResponse
{
    return send($token, $cid, $body, extra: ['d' => [
        'type' => 'text',
        'body' => $body,
        'parent_message_id' => $parent,
    ]]);
}

/** Every column of a message, so "not modified in any way" is a comparison. */
function parentMessageRow(int $messageId): array
{
    return (array) DB::table('messages')->where('id', $messageId)->first();
}

/** The counters and the chat-list denormalisation a refused send must not move. */
function parentMessageConversation(int $conversationId): array
{
    return (array) DB::table('conversations')->where('id', $conversationId)->select(
        'last_seq', 'last_rev', 'last_message_at', 'last_message_preview', 'last_message_sender_id',
    )->first();
}

/**
 * How many times the parent probe ran, counted by its own statement.
 *
 * Narrow enough to exclude the dedupe probe, which reads `messages` on every send by
 * `(sender_id, client_id)`.
 */
function parentMessageProbeCounter(): object
{
    $counter = new class
    {
        public int $probes = 0;
    };

    DB::listen(function ($query) use ($counter) {
        if (str_contains($query->sql, 'SELECT 1 FROM messages WHERE id = ')) {
            $counter->probes++;
        }
    });

    return $counter;
}

it('accepts a parent in the same conversation and modifies the parent in no way', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $parent = (int) send($ravi, $cid, 'the original')->assertStatus(201)->json('d.message_id');
    $before = parentMessageRow($parent);

    $response = parentMessageSend($asha, $cid, 'the reply', $parent)->assertStatus(201);

    $reply = (int) $response->json('d.message_id');

    expect((int) DB::table('messages')->find($reply)->parent_message_id)->toBe($parent)
        ->and((int) $response->json('d.seq'))->toBe(2)
        /*
         * The ack does NOT echo the parent, and that is the one asymmetry with `attachment`,
         * which it does carry: the server derives an attachment's kind, mime, size and
         * dimensions from bytes the client could not have known, whereas the parent is a value
         * the caller supplied and already holds. A seventh ack key for a value the caller sent
         * is redundancy with a drift risk and no reader.
         */
        ->and($response->json('d'))->not->toHaveKey('parent_message_id');

    // The parent is quoted, never touched: no `rev`, no marker, no counter of its own. A reply
    // count is derived by the reader that needs it.
    expect(parentMessageRow($parent))->toBe($before);
});

it('accepts a tombstoned parent', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $parent = (int) send($ravi, $cid, 'doomed')->json('d.message_id');
    $this->withToken($ravi)->deleteJson("/api/v1/messages/{$parent}")->assertOk();

    // The probe deliberately does not test `deleted_at`: the quote renders the deletion
    // marker, which is the honest rendering of "someone replied to a message that has since
    // been deleted".
    $reply = (int) parentMessageSend($asha, $cid, 'replying anyway', $parent)
        ->assertStatus(201)->json('d.message_id');

    expect((int) DB::table('messages')->find($reply)->parent_message_id)->toBe($parent)
        ->and(DB::table('messages')->find($parent)->deleted_at)->not->toBeNull();
});

it('accepts a reply to a reply with no depth limit', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $parent = (int) send($ravi, $cid, 'depth 0')->json('d.message_id');

    // A cycle would require a message to be its own ancestor, and a message being inserted
    // cannot be an ancestor of anything -- its id does not exist until the INSERT that names
    // its parent has already been written. So there is no recursive check, no depth column and
    // no CHECK constraint to be tested here.
    foreach ([1, 2, 3, 4] as $depth) {
        $token = $depth % 2 === 0 ? $ravi : $asha;

        $child = (int) parentMessageSend($token, $cid, "depth {$depth}", $parent)
            ->assertStatus(201)->json('d.message_id');

        expect((int) DB::table('messages')->find($child)->parent_message_id)->toBe($parent);

        $parent = $child;
    }

    expect(DB::table('messages')->where('conversation_id', $cid)->whereNotNull('parent_message_id')->count())
        ->toBe(4);
});

/* Refused with a 422 that consumes nothing */

it('refuses a parent outside the conversation with one 422 that costs no seq', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    // A message that exists, in a conversation this send does not name.
    ['token' => $mira, 'user' => $miraUser] = signIn('mira@example.com', 'mira_v');
    $miraCid = (int) DB::table('participants')->where('user_id', $miraUser->id)->value('conversation_id');
    $elsewhere = (int) send($mira, $miraCid, 'somewhere else')->json('d.message_id');

    send($ravi, $cid, 'a first message')->assertStatus(201);

    $before = parentMessageConversation($cid);
    $counter = parentMessageProbeCounter();

    $bodies = [
        // The predicate is `(id, conversation_id)` TOGETHER and never id alone, so "no such
        // message" and "a message in a conversation you named" are one answer -- which is what
        // makes naming a field safe here.
        'another conversation' => parentMessageSend($ravi, $cid, 'reply', $elsewhere)
            ->assertStatus(422)
            ->assertJsonPath('error.code', 'validation_failed')
            ->assertJsonPath('error.fields.parent_message_id', ['not_in_conversation'])
            ->getContent(),
        'nonexistent' => parentMessageSend($ravi, $cid, 'reply', 999999)
            ->assertStatus(422)
            ->assertJsonPath('error.fields.parent_message_id', ['not_in_conversation'])
            ->getContent(),
        // A non-numeric parameter cannot name a message, so "not in conversation" is the
        // honest answer; a second code would split one refusal in two for no reader, and
        // passing it through to Postgres would turn a client bug into a `22P02` and a 500.
        'not an integer' => parentMessageSend($ravi, $cid, 'reply', 'not-a-number')
            ->assertStatus(422)
            ->assertJsonPath('error.fields.parent_message_id', ['not_in_conversation'])
            ->getContent(),
    ];

    expect(array_unique(array_values($bodies)))->toHaveCount(1);

    // Two probes for three refusals: the non-integer never reaches the database.
    expect($counter->probes)->toBe(2);

    // Rejected before the transaction opened, so there is no `seq` to give back because none
    // was taken, and the chat list still describes the last message that actually landed.
    expect(parentMessageConversation($cid))->toBe($before)
        ->and(DB::table('messages')->where('conversation_id', $cid)->count())->toBe(1);
});

it('refuses a reply into a conversation the sender is not in with a 404 from the allocation', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $parent = (int) send($ravi, $cid, 'in their dm')->json('d.message_id');

    ['token' => $mira] = signIn('mira@example.com', 'mira_v');

    $before = parentMessageConversation($cid);

    /*
     * The parent probe PASSES here -- the parent really is in the conversation named -- and
     * the transaction's allocating statement then returns zero rows because Mira is not a
     * participant. So a stranger naming a real message id learns nothing the 422 could have
     * told them: the answer is the same 404 any send into a conversation they are not in
     * receives.
     */
    $refused = parentMessageSend($mira, $cid, 'butting in', $parent)
        ->assertStatus(404)
        ->assertJsonPath('error.code', 'not_found')
        ->getContent();

    expect($refused)->toBe(send($mira, $cid, 'butting in')->assertStatus(404)->getContent())
        ->and(parentMessageConversation($cid))->toBe($before);
});

/* An edit does not move a parent */

it('discards a parent_message_id carried on an edit', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $first = (int) send($ravi, $cid, 'the original')->json('d.message_id');
    $second = (int) send($ravi, $cid, 'another one')->json('d.message_id');

    $reply = (int) parentMessageSend($ravi, $cid, 'the reply', $first)
        ->assertStatus(201)->json('d.message_id');

    // `EditMessage`'s UPDATE names `body`, `edited_at` and `rev`. A parent is immutable for
    // the life of the message for the same reason the attachment reference is -- and unlike
    // the attachment, an edit that names a different one is not even refused, because nothing
    // reads the field.
    $this->withToken($ravi)->patchJson("/api/v1/messages/{$reply}", ['d' => [
        'body' => 'the reply, corrected',
        'parent_message_id' => $second,
    ]])->assertOk()->assertJsonPath('d.body', 'the reply, corrected');

    expect((int) DB::table('messages')->find($reply)->parent_message_id)->toBe($first);

    // And an edit cannot give a parent to a message composed without one.
    $this->withToken($ravi)->patchJson("/api/v1/messages/{$second}", ['d' => [
        'body' => 'another one, corrected',
        'parent_message_id' => $first,
    ]])->assertOk();

    expect(DB::table('messages')->find($second)->parent_message_id)->toBeNull();
});
