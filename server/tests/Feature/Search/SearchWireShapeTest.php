<?php

declare(strict_types=1);

use Illuminate\Support\Str;
use Tests\Support\Media;

/*
 * The row shape is MessageSerialiser's
 *
 * The media lesson restated.
 */

it('returns a row byte-identical to the same message on /sync, attachment and reactions included', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $term = 'zqw'.Str::lower(Str::random(12));

    $attachment = Media::attachment($raviId, 'image');

    $id = (int) Media::send($ravi, $cid, $attachment->id, 'media', ['body' => "the cake {$term}"])
        ->assertCreated()->json('d.message_id');

    // Two reactions from two users, so the list is not a one-element accident.
    react($ravi, $id, '👍')->assertOk();
    react($asha, $id, '🎉')->assertOk();

    $fromSearch = searchApi($ravi, $term)->assertOk()->json('results');

    expect($fromSearch)->toHaveCount(1);

    $batch = batchFor(sync($ravi), $cid);
    $fromSync = null;

    foreach ($batch['messages'] as $message) {
        if ((int) $message['id'] === $id) {
            $fromSync = $message;
        }
    }

    expect($fromSync)->not->toBeNull();

    /*
     * Byte-identical INSIDE the wrapper: same keys, same values, same order. A `toBe()` on the
     * decoded arrays would pass with the keys reordered, which is a difference no client cares
     * about -- but re-encoding both and comparing the JSON is what makes "one decoder" a
     * mechanical fact rather than an approximate one.
     */
    expect(json_encode($fromSearch[0]['message'], JSON_THROW_ON_ERROR))
        ->toBe(json_encode($fromSync, JSON_THROW_ON_ERROR));

    // The attachment and the reactions rode along for free -- there is no second serialiser
    // and no second join in the search path.
    expect($fromSearch[0]['message'])->toHaveKey('attachment');
    expect($fromSearch[0]['message']['attachment']['id'])->toBe((int) $attachment->id);
    expect($fromSearch[0]['message']['reactions'])->toHaveCount(2);
});

it('wraps each result in exactly cid and message, with cid a string', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $term = 'zqw'.Str::lower(Str::random(12));

    send($ravi, $cid, "hello {$term}")->assertCreated();

    $result = searchApi($ravi, $term)->assertOk()->json('results.0');

    /*
     * `MessageSerialiser::compose()` deliberately does not emit `conversation_id` -- adding it
     * would put ~20 bytes x 200 rows on every `/sync` and every `msg.new`, forever, for a fact
     * the container already carries once. A cross-conversation result list needs it on every
     * row, so the row is WRAPPED rather than widened.
     */
    expect(array_keys($result))->toBe(['cid', 'message']);
    expect($result['cid'])->toBeString();
    expect($result['cid'])->toBe((string) $cid);

    // ...and the fact stayed off the message row, which is the half that would otherwise be
    // invisible.
    expect($result['message'])->not->toHaveKey('conversation_id');
});

it('omits attachment and reactions on a plain text row, exactly as /sync does', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $term = 'zqw'.Str::lower(Str::random(12));

    send($ravi, $cid, "plain {$term}")->assertCreated();

    $message = searchApi($ravi, $term)->assertOk()->json('results.0.message');

    // Absent entirely, never `null` or `[]` -- the difference between "this message has no
    // attachment" and "this message's attachment failed to load".
    expect($message)->not->toHaveKey('attachment');
    expect($message)->not->toHaveKey('reactions');

    // The thirteen unconditional keys, in order.
    expect(array_keys($message))->toBe([
        'id', 'client_id', 'sender_id', 'sender_device_id', 'seq', 'rev',
        'type', 'body', 'created_at', 'edited_at', 'deleted_at', 'parent_message_id',
        'album_id',
    ]);
});

it('carries a reply the same way /sync does', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $term = 'zqw'.Str::lower(Str::random(12));

    $parent = (int) send($ravi, $cid, "parent {$term}")->assertCreated()->json('d.message_id');

    $reply = (int) send($ravi, $cid, "reply {$term}", null, [
        'd' => ['type' => 'text', 'body' => "reply {$term}", 'parent_message_id' => $parent],
    ])->assertCreated()->json('d.message_id');

    $results = searchApi($ravi, $term)->assertOk()->json('results');

    $byId = [];

    foreach ($results as $result) {
        $byId[(int) $result['message']['id']] = $result['message'];
    }

    expect($byId[$reply]['parent_message_id'])->toBe($parent);
    // Present and null on the parent, because it is a COLUMN of the message and not
    // conditional sibling data.
    expect($byId[$parent]['parent_message_id'])->toBeNull();
});

it('answers a plain JSON body, not an Envelope', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $term = 'zqw'.Str::lower(Str::random(12));

    send($ravi, $cid, "hello {$term}")->assertCreated();

    $payload = searchApi($ravi, $term)->assertOk()->json();

    // Matching `/conversations`, `/users`, `/attachments` and `/config`: the envelope is for
    // operations, and every plain read already answers plain JSON.
    expect($payload)->not->toHaveKey('v');
    expect($payload)->not->toHaveKey('t');
    expect($payload)->not->toHaveKey('d');
    expect(array_keys($payload))->toBe(['results', 'next_cursor', 'has_more']);
});
