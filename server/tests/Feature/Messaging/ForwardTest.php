<?php

declare(strict_types=1);

use App\Jobs\FanOutMessage;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Tests\Support\Media;
use Tests\Support\Sweeps;

beforeEach(function (): void {
    Storage::fake('local');
});

/**
 * A serialised message row with every fact that must differ between two distinct messages
 * replaced by a constant.
 *
 * `id`/`message_id`, `client_id`, `seq`, `rev` and `created_at` are the whole list, and it is
 * deliberately short: anything else that differed between a forward and a typed message is the
 * defect this comparison exists to catch, so nothing else may be normalised away.
 * `attachment.id` is included for the media case, where two distinct attachments is the CORRECT
 * outcome and the sharing is what must not show.
 *
 * @param  array<string, mixed>  $message
 * @return array<string, mixed>
 */
function forwardShape(array $message): array
{
    foreach (['id', 'message_id', 'client_id', 'seq', 'rev', 'created_at'] as $varying) {
        if (array_key_exists($varying, $message)) {
            $message[$varying] = '<varies>';
        }
    }

    if (isset($message['attachment']['id'])) {
        $message['attachment']['id'] = '<varies>';
    }

    return $message;
}

/**
 * The `msg.new` payload for one message, captured off the broadcaster.
 *
 * Named for this file rather than shared: a `function` declared in a Pest file is visible to
 * every file in the same process, which under `--parallel` is an arbitrary subset -- so two
 * files declaring `msgNewFor()` is a fatal redeclaration nobody can reproduce serially.
 *
 * @return array<string, mixed>
 */
function forwardMsgNew(int $messageId, int $cid): array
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
function forwardSyncRow(string $token, int $cid, string $clientId): array
{
    $row = collect(batchFor(sync($token, [$cid => 0]), $cid)['messages'])
        ->firstWhere('client_id', $clientId);

    expect($row)->not->toBeNull('the message was not in the sync batch, so this asserted nothing');

    return $row;
}

/** A second conversation for `$token`'s user, with a freshly created peer. */
function forwardDestination(string $token, string $peer = 'kiran'): int
{
    ['user' => $user] = signIn("{$peer}@example.com", "{$peer}_f", 'Pixel 7');

    return (int) test()->withToken($token)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $user->id])
        ->json('conversation.id');
}

/* A text forward is the same request as typing the text */

it('serialises a forwarded text message identically to the same text typed, on all four paths', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $term = 'zqw'.Str::lower(Str::random(12));
    $body = "meet at the pier {$term}";

    // The source, in the conversation being forwarded FROM.
    send($ravi, $cid, $body)->assertCreated();

    $destination = forwardDestination($ravi);

    // The forward: a send carrying a copy of the source's body, with a fresh client_id and
    // naming no source. There is no other request to make.
    $forwardClient = (string) Str::uuid();
    $forward = send($ravi, $destination, $body, clientId: $forwardClient)->assertCreated();

    // The control: the same text typed into the same conversation.
    $typedClient = (string) Str::uuid();
    $typed = send($ravi, $destination, $body, clientId: $typedClient)->assertCreated();

    // 1. The ack.
    expect(forwardShape($forward->json('d')))->toEqual(forwardShape($typed->json('d')));

    // 2. `msg.new`.
    $forwardId = (int) $forward->json('d.message_id');
    $typedId = (int) $typed->json('d.message_id');

    expect(forwardShape(forwardMsgNew($forwardId, $destination)))
        ->toEqual(forwardShape(forwardMsgNew($typedId, $destination)));

    // 3. A sync batch.
    expect(forwardShape(forwardSyncRow($ravi, $destination, $forwardClient)))
        ->toEqual(forwardShape(forwardSyncRow($ravi, $destination, $typedClient)));

    // 4. A history read.
    $results = searchApi($ravi, $term)->assertOk()->json('results');

    $rows = collect($results)->filter(fn (array $r): bool => (int) $r['cid'] === $destination)->values();

    expect($rows)->toHaveCount(2)
        ->and(forwardShape($rows[0]['message']))->toEqual(forwardShape($rows[1]['message']));

    // And the row itself: no parent, and nothing anywhere naming a source. A reply names a
    // message within one conversation; a forward's source is a message the destination's
    // participants cannot read.
    $row = DB::table('messages')->find($forwardId);

    expect($row->parent_message_id)->toBeNull()
        ->and($row->body)->toBe($body)
        ->and($row->type)->toBe('text');

    foreach (array_keys((array) $row) as $column) {
        expect($column)->not->toContain('forward')
            ->and($column)->not->toContain('source');
    }
});

it('is three independent sends when one gesture forwards into three conversations', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $body = 'the same words in three places';

    send($ravi, $cid, $body)->assertCreated();

    $sent = [];

    foreach (['kiran', 'nadia', 'omar'] as $peer) {
        $destination = forwardDestination($ravi, $peer);

        $sent[] = send($ravi, $destination, $body)->assertCreated()->json('d');
    }

    // Three messages, each with its own identity and its own seq, and no server -side gesture
    // that produced them: the ≤5 bound is an INTERFACE bound, and this is what that means
    // concretely.
    expect(collect($sent)->pluck('message_id')->unique())->toHaveCount(3)
        ->and(collect($sent)->pluck('client_id')->unique())->toHaveCount(3);

    // Each landed on its own, in its own conversation, at seq 1.
    foreach ($sent as $ack) {
        expect((int) $ack['seq'])->toBe(1)
            ->and(DB::table('messages')->find($ack['message_id'])->parent_message_id)->toBeNull();
    }
});

/* Two messages, and the only thing they had in common was a moment */

it('leaves the forward untouched by an edit and a delete of its source, and the source untouched by the forward s delete', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $sourceId = (int) send($ravi, $cid, 'the original wording')->assertCreated()->json('d.message_id');

    $destination = forwardDestination($ravi);
    $forwardId = (int) send($ravi, $destination, 'the original wording')->assertCreated()->json('d.message_id');

    $forwardBefore = (array) DB::table('messages')->find($forwardId);

    test()->withToken($ravi)
        ->patchJson("/api/v1/messages/{$sourceId}", ['body' => 'the corrected wording'])
        ->assertOk();

    // The edit reached the source alone. Not the body, not `edited_at`, not `rev` -- the
    // forward is not a view of the source, it is a message.
    expect((array) DB::table('messages')->find($forwardId))->toBe($forwardBefore);

    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$sourceId}")->assertOk();

    expect((array) DB::table('messages')->find($forwardId))->toBe($forwardBefore);

    // ...and in the other direction. The source is a tombstone by now, so what is asserted is
    // that deleting the forward changes nothing further about it.
    $sourceBefore = (array) DB::table('messages')->find($sourceId);

    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$forwardId}")->assertOk();

    expect((array) DB::table('messages')->find($sourceId))->toBe($sourceBefore);
});

/* A media forward: its own attachment, and no disclosure of the sharing */

it('gives a media forward its own attachment id and discloses the sharing on neither row', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $source = Sweeps::withFiles(Media::attachment($raviId));

    $sourceAck = Media::send($ravi, $cid, $source->id)->assertStatus(201)->json('d');

    $destination = forwardDestination($ravi);

    $derivedId = (int) Media::derive($ravi, $source->id)->assertStatus(201)->json('attachment.id');
    $forwardAck = Media::send($ravi, $destination, $derivedId)->assertStatus(201)->json('d');

    // Its own identifier, independently addressable and independently downloadable -- and the
    // same nine keys, so a renderer cannot tell.
    expect($forwardAck['attachment']['id'])->toBe($derivedId)
        ->and($forwardAck['attachment']['id'])->not->toBe($sourceAck['attachment']['id'])
        ->and(array_keys($forwardAck['attachment']))->toBe(array_keys($sourceAck['attachment']));

    // Every field describing the bytes is equal, which is what makes the two bubbles render
    // alike; the identifiers are what makes them two messages.
    expect(forwardShape($forwardAck['attachment']))->toEqual(forwardShape($sourceAck['attachment']));

    // Neither wire row names the other, on any path. One file, two ids, and nothing relating
    // them but a storage key the wire never carries.
    $forwardRow = forwardMsgNew((int) $forwardAck['message_id'], $destination);
    $sourceRow = forwardMsgNew((int) $sourceAck['message_id'], $cid);

    expect(json_encode($forwardRow))->not->toContain('"'.$sourceAck['attachment']['id'].'"')
        ->and(json_encode($forwardRow))->not->toContain((string) $source->getRawOriginal('storage_key'))
        ->and(json_encode($sourceRow))->not->toContain((string) $source->getRawOriginal('storage_key'));

    // The database says the same: no column records provenance, so the only thing relating the
    // two rows is the key they share.
    $derived = Media::row($derivedId);

    expect($derived->storage_key)->toBe(Media::row((int) $source->id)->storage_key);

    foreach (array_keys((array) $derived) as $column) {
        expect($column)->not->toContain('derived')
            ->and($column)->not->toContain('source')
            ->and($column)->not->toContain('forward')
            ->and($column)->not->toContain('parent');
    }
});

/* The destination is gated by the send, and by nothing else */

it('refuses a forward into a conversation the sender is not in, through the ordinary send gate', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $source = Sweeps::withFiles(Media::attachment($raviId));
    Media::send($ravi, $cid, $source->id)->assertStatus(201);

    // A conversation between two other people entirely.
    ['token' => $kiran] = signIn('kiran@example.com', 'kiran_f', 'Pixel 7');
    ['user' => $nadia] = signIn('nadia@example.com', 'nadia_f', 'Pixel 6');

    $theirs = (int) test()->withToken($kiran)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $nadia->id])
        ->json('conversation.id');

    $before = Media::conversationState($theirs);

    // Deriving is fine -- Ravi may read his own conversation's bytes -- and the SEND is where
    // the destination is checked, by the rule that gates every send. No additional destination
    // check is required or permitted.
    $derivedId = (int) Media::derive($ravi, $source->id)->assertStatus(201)->json('attachment.id');

    Media::send($ravi, $theirs, $derivedId)->assertStatus(404);
    send($ravi, $theirs, 'a text forward into a room I am not in')->assertStatus(404);

    expect(Media::conversationState($theirs))->toBe($before)
        // The derived row was not bound by a refused send, so it remains an ordinary unbound
        // attachment the orphan sweep will collect.
        ->and(Media::row($derivedId)->message_id)->toBeNull();
});
