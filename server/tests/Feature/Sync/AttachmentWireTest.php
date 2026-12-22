<?php

declare(strict_types=1);

use App\Jobs\FanOutMessage;
use App\Models\Attachment;
use App\Models\Message;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

/*
 * The attachment on the wire
 *
 * The failure this file exists to prevent: a device that receives `attachment` on `msg.new` and
 * not in a `/sync` batch renders the photo live and an empty bubble after any reconnect,
 * FOREVER. Two hand-built arrays drifting is not hypothetical -- they were identical, built
 * from identical SELECTs, with nothing keeping them that way, which is why `MessageSerialiser`
 * exists.
 */

/**
 * A real message through the real send path, converted in place to a media or voice row with
 * an attachment bound to it.
 *
 * @param  array<string, mixed>  $state
 * @return array{client_id: string, message_id: int, attachment: Attachment}
 */
function boundMessage(string $token, int $cid, string $type, string $factoryState, array $state = []): array
{
    $clientId = (string) Str::uuid();

    send($token, $cid, 'a caption', clientId: $clientId)->assertCreated();

    $messageId = (int) DB::table('messages')->where('client_id', $clientId)->value('id');

    DB::table('messages')->where('id', $messageId)->update(['type' => $type] + $state);

    $message = Message::query()->findOrFail($messageId);

    /** @var Attachment $attachment */
    $attachment = Attachment::factory()->{$factoryState}()->boundTo($message)->create();

    return ['client_id' => $clientId, 'message_id' => $messageId, 'attachment' => $attachment];
}

/**
 * The `msg.new` payload for one message, captured off the broadcaster.
 *
 * @return array<string, mixed>
 */
function msgNewFor(int $messageId, int $cid): array
{
    $recorder = recordBroadcasts();

    (new FanOutMessage($messageId, $cid))->handle();

    $frame = collect($recorder->sent)->firstWhere('event', 'msg.new');

    expect($frame)->not->toBeNull('no msg.new frame was broadcast, so this asserted nothing');

    return $frame['payload']['d'];
}

/**
 * One row out of a `/sync` batch, by client_id.
 *
 * @return array<string, mixed>
 */
function syncRowFor(string $token, int $cid, string $clientId): array
{
    $batch = batchFor(sync($token, [$cid => 0]), $cid);

    $row = collect($batch['messages'])->firstWhere('client_id', $clientId);

    expect($row)->not->toBeNull('the message was not in the sync batch, so this asserted nothing');

    return $row;
}

it('serialises the same attachment object on msg new and in a sync batch', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    ['client_id' => $clientId, 'message_id' => $messageId] = boundMessage($ravi, $cid, 'media', 'image');

    $frame = msgNewFor($messageId, $cid);
    $row = syncRowFor($ravi, $cid, $clientId);

    expect($frame)->toHaveKey('attachment');
    expect($row)->toHaveKey('attachment');

    // Byte-identical, not merely equivalent: encoded, so key ORDER counts too. A client
    // decoding one shape and not the other is the whole failure.
    expect(json_encode($row['attachment'], JSON_THROW_ON_ERROR))
        ->toBe(json_encode($frame['attachment'], JSON_THROW_ON_ERROR));

    // And the whole row, which is the stronger claim the extraction bought.
    expect(json_encode($row, JSON_THROW_ON_ERROR))->toBe(json_encode($frame, JSON_THROW_ON_ERROR));
});

it('carries no attachment key at all on a text row', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $clientId = (string) Str::uuid();
    send($ravi, $cid, 'just words', clientId: $clientId)->assertCreated();

    $messageId = (int) DB::table('messages')->where('client_id', $clientId)->value('id');

    // ABSENT, never "attachment": null. The difference is between "this message has no
    // attachment" and "this message's attachment failed to load", and the client renders them
    // differently.
    expect(msgNewFor($messageId, $cid))->not->toHaveKey('attachment');
    expect(syncRowFor($ravi, $cid, $clientId))->not->toHaveKey('attachment');
});

it('carries no attachment key on a tombstoned media row', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    ['client_id' => $clientId, 'message_id' => $messageId] = boundMessage($ravi, $cid, 'media', 'image');

    // The delete destroyed its content, so the row is a tombstone for every purpose and
    // renders as one -- not as a media bubble with nothing behind it. The attachment row
    // survives (eviction needs something to act on); the WIRE object does not.
    DB::table('messages')->where('id', $messageId)->update(['deleted_at' => now(), 'body' => null]);

    expect(msgNewFor($messageId, $cid))->not->toHaveKey('attachment');
    expect(syncRowFor($ravi, $cid, $clientId))->not->toHaveKey('attachment');

    expect(DB::table('attachments')->where('message_id', $messageId)->count())
        ->toBe(1, 'the attachment row stays; only its wire object goes');
});

/* Fields that do not apply to a kind are NULL, not omitted and not zero */

it('gives an image a null duration and a voice note null dimensions', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    ['client_id' => $imageId] = boundMessage($ravi, $cid, 'media', 'image');
    ['client_id' => $voiceId] = boundMessage($ravi, $cid, 'voice', 'voice', ['body' => null]);

    $batch = batchFor(sync($ravi, [$cid => 0]), $cid);
    $rows = collect($batch['messages'])->keyBy('client_id');

    $image = $rows[$imageId]['attachment'];

    expect($image['kind'])->toBe('image');
    expect($image)->toHaveKey('duration_ms');
    expect($image['duration_ms'])->toBeNull();
    expect($image['width'])->toBe(2048);
    expect($image['height'])->toBe(2731);
    expect($image['blurhash'])->not->toBeNull();

    $voice = $rows[$voiceId]['attachment'];

    expect($voice['kind'])->toBe('voice');
    expect($voice['duration_ms'])->toBe(90000);
    // Null, present. The client's renderer branches on null; an omitted key decodes to the
    // same thing only because every optional field on WireAttachment is defaulted, and relying
    // on that would make the contract depend on the client's tolerance rather than on the
    // server's promise.
    expect($voice)->toHaveKeys(['width', 'height', 'blurhash']);
    expect($voice['width'])->toBeNull();
    expect($voice['height'])->toBeNull();
    expect($voice['blurhash'])->toBeNull();
});

it('carries the exact twelve keys and nothing that names a storage location', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    ['client_id' => $clientId, 'attachment' => $attachment] = boundMessage($ravi, $cid, 'media', 'image');

    $object = syncRowFor($ravi, $cid, $clientId)['attachment'];

    expect(array_keys($object))->toBe([
        'id', 'kind', 'mime', 'size', 'width', 'height', 'duration_ms', 'blurhash',
        'filename', 'animated', 'borderless', 'evicted',
    ]);

    // No URL, no storage key, no path, no bytes.
    $encoded = json_encode($object, JSON_THROW_ON_ERROR);

    expect($encoded)->not->toContain($attachment->getRawOriginal('storage_key'));
    expect($encoded)->not->toContain($attachment->getRawOriginal('thumb_key'));
    expect($encoded)->not->toContain('http');
    expect($encoded)->not->toContain('att/');
});

it('reports eviction as a boolean and never as a timestamp', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    ['client_id' => $clientId, 'attachment' => $attachment] = boundMessage($ravi, $cid, 'media', 'image');

    $before = syncRowFor($ravi, $cid, $clientId)['attachment'];
    expect($before['evicted'])->toBeFalse();

    $attachment->forceFill(['storage_key' => null, 'evicted_at' => now()])->save();

    $after = syncRowFor($ravi, $cid, $clientId)['attachment'];

    expect($after['evicted'])->toBeTrue();
    expect($after)->not->toHaveKey('evicted_at');

    // "Every other field of the object is unchanged from before the reclamation" -- the row
    // keeps its dimensions and its BlurHash, which is what lets the bubble still lay out and
    // still show a blur.
    expect(collect($after)->except('evicted')->all())->toBe(collect($before)->except('evicted')->all());
});

/* One query per batch, not one per row */

it('issues one attachment query for a batch of forty media rows', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $seq = (int) DB::table('messages')->where('conversation_id', $cid)->max('seq');

    for ($i = 1; $i <= 40; $i++) {
        $message = Message::factory()->create([
            'conversation_id' => $cid,
            'sender_id' => DB::table('participants')->where('conversation_id', $cid)->value('user_id'),
            'type' => 'media',
            'seq' => $seq + $i,
            'rev' => $seq + $i,
        ]);

        Attachment::factory()->image()->boundTo($message)->create();
    }

    $attachmentQueries = 0;

    DB::listen(function ($query) use (&$attachmentQueries) {
        if (str_contains(strtolower($query->sql), 'from attachments')) {
            $attachmentQueries++;
        }
    });

    $batch = batchFor(sync($ravi, [$cid => 0]), $cid);

    expect(collect($batch['messages'])->where('type', 'media'))->toHaveCount(40);
    expect(collect($batch['messages'])->every(fn ($m) => $m['type'] !== 'media' || isset($m['attachment'])))->toBeTrue();

    // A sync batch is up to 200 messages and runs on cold start, on socket subscribe, on every
    // foreground and on every push wake. One query per row is 200 round trips on the hottest
    // path in the product.
    expect($attachmentQueries)->toBe(1);
});
