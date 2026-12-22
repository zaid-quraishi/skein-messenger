<?php

declare(strict_types=1);

use App\Models\Attachment;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Tests\Support\Media;
use Tests\Support\Sweeps;

beforeEach(function (): void {
    Storage::fake('local');
});

/**
 * A bound, live attachment in `$cid` uploaded by `$uploaderId`, with its bytes on disk -- the
 * state a forward is offered from.
 *
 * @return array{0: Attachment, 1: int}
 */
function derivable(string $token, int $uploaderId, int $cid, string $kind = 'image'): array
{
    $attachment = Sweeps::withFiles(Media::attachment($uploaderId, $kind));

    $messageId = (int) Media::send($token, $cid, $attachment->id, type: $kind === 'voice' ? 'voice' : 'media')
        ->assertStatus(201)
        ->json('d.message_id');

    return [$attachment, $messageId];
}

/* The row it produces, and the bytes it does not write */

it('gives the deriver a new unbound row over the source s own bytes and writes no file', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    [$source] = derivable($ravi, $raviId, $cid);

    $filesBefore = Sweeps::disk()->allFiles('att');

    $response = Media::derive($asha, $source->id)->assertStatus(201);

    $derivedId = (int) $response->json('attachment.id');

    expect($derivedId)->not->toBe((int) $source->id);

    $derived = Media::row($derivedId);
    $original = Media::row((int) $source->id);

    // Its own identity, the deriver as uploader, unbound, and its own `upload_key` -- minted
    // server-side, so a derived row can never collide with an upload a client is retrying.
    expect((int) $derived->uploader_id)->toBe($ashaId)
        ->and($derived->message_id)->toBeNull()
        ->and($derived->evicted_at)->toBeNull()
        ->and($derived->upload_key)->not->toBe($original->upload_key);

    foreach ([
        'storage_key', 'thumb_key', 'kind', 'mime', 'size', 'width', 'height',
        'duration_ms', 'blurhash', 'animated', 'borderless',
    ] as $column) {
        expect($derived->{$column})->toBe($original->{$column}, "derive did not copy {$column}");
    }

    // Not one byte was written. Two rows, one file -- which is the entire reason the endpoint
    // exists rather than a copy being made.
    expect(Sweeps::disk()->allFiles('att'))->toBe($filesBefore);

    // The source is untouched by the derive in every respect.
    expect((array) $original)->toBe((array) Media::row((int) $source->id));
});

it('answers with the upload response s own ten keys and never a storage key', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    [$source] = derivable($ravi, $raviId, $cid);

    $body = Media::derive($asha, $source->id)->assertStatus(201)->json('attachment');

    // `MessageSerialiser::attachment()`'s shape, so a forwarding client lays out its pending
    // bubble from exactly the fields an upload gives it.
    expect(array_keys($body))->toBe([
        'id', 'kind', 'mime', 'size', 'width', 'height', 'duration_ms', 'blurhash',
        'filename', 'animated', 'borderless', 'evicted',
    ]);

    expect($body['filename'])->toBeNull();

    expect($body['animated'])->toBeFalse()
        ->and($body['borderless'])->toBeFalse();

    expect($body['evicted'])->toBeFalse()
        ->and($body['kind'])->toBe('image')
        ->and($body['size'])->toBe((int) $source->size);

    // The only handle on the bytes is the attachment id, resolved through the
    // participant-gated download route.
    expect(json_encode($body))->not->toContain((string) $source->getRawOriginal('storage_key'));
});

/* It binds by the ordinary rule, and by no other */

it('binds the derived row through an ordinary send and refuses a second one as a conflict', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    [$source, $sourceMessageId] = derivable($ravi, $raviId, $cid);

    // Asha's own second conversation -- the destination of the forward.
    ['user' => $kiran] = signIn('kiran@example.com', 'kiran_s', 'Pixel 7');

    $destination = (int) test()->withToken($asha)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $kiran->id])
        ->json('conversation.id');

    $derivedId = (int) Media::derive($asha, $source->id)->assertStatus(201)->json('attachment.id');

    $forward = Media::send($asha, $destination, $derivedId)->assertStatus(201);

    expect((int) $forward->json('d.attachment.id'))->toBe($derivedId)
        ->and((int) Media::row($derivedId)->message_id)->toBe((int) $forward->json('d.message_id'));

    // Bound once and forever, exactly as an uploaded attachment is.
    $before = Media::conversationState($destination);

    Media::send($asha, $destination, $derivedId)
        ->assertStatus(409)
        ->assertJsonPath('error.code', 'attachment_conflict');

    expect(Media::conversationState($destination))->toBe($before);

    // And the source's own binding is untouched by all of it.
    expect((int) Media::row((int) $source->id)->message_id)->toBe($sourceMessageId);
});

it('refuses a send from anyone but the deriver, because only the uploader may bind', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    [$source] = derivable($ravi, $raviId, $cid);

    $derivedId = (int) Media::derive($asha, $source->id)->assertStatus(201)->json('attachment.id');

    // Ravi is a participant of `$cid` and can read the bytes -- and still may not bind a row
    // Asha derived. `uploader_id` is the rule and the derive wrote the deriver into it.
    Media::send($ravi, $cid, $derivedId)
        ->assertStatus(404)
        ->assertJsonPath('error.code', 'attachment_not_found');

    expect(Media::row($derivedId)->message_id)->toBeNull();
});

/* Authorisation is the join, so the refusals are indistinguishable */

it('refuses a stranger and an unknown identifier with byte-identical answers', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    [$source] = derivable($ravi, $raviId, $cid);

    ['token' => $stranger] = signIn('kiran@example.com', 'kiran_s', 'Pixel 7');

    $responses = [];

    // A real attachment in a conversation the caller is not in; an id matching nothing at all;
    // and a segment that is not a number.
    foreach ([$source->id, 999_999, 'not-a-number'] as $id) {
        $responses[] = Media::derive($stranger, $id)
            ->assertStatus(404)
            ->assertJsonPath('error.code', 'attachment_not_found')
            ->getContent();
    }

    // Same status, same keys, same code, same message. Anything less tells a stranger whether
    // an attachment they cannot read exists.
    expect(array_unique($responses))->toHaveCount(1);

    // Nothing was created and the source is untouched.
    expect(DB::table('attachments')->count())->toBe(1);
});

it('refuses a member who has left the source s conversation exactly as it refuses a stranger', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha] = pair();

    $group = (int) createGroup($ravi, ['asha'], 'Trip')->assertStatus(201)->json('conversation.id');

    [$source] = derivable($ravi, $raviId, $group);

    // A participant while they were in it...
    Media::derive($asha, $source->id)->assertStatus(201);

    test()->withToken($asha)
        ->deleteJson("/api/v1/conversations/{$group}/participants/me")
        ->assertSuccessful();

    // ...and nothing at all once they are not. Access is evaluated at request time; a message
    // a device already holds confers no standing right.
    Media::derive($asha, $source->id)
        ->assertStatus(404)
        ->assertJsonPath('error.code', 'attachment_not_found');
});

it('refuses a derive of a tombstoned source', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    [$source, $messageId] = derivable($ravi, $raviId, $cid);

    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$messageId}")->assertOk();

    // A tombstone destroyed its content and is not a source -- and it says so with the same
    // answer a stranger gets, because `m.deleted_at IS NULL` sits in both the derive statement
    // and its failure-path probe.
    Media::derive($asha, $source->id)
        ->assertStatus(404)
        ->assertJsonPath('error.code', 'attachment_not_found');

    expect(DB::table('attachments')->count())->toBe(1);
});

it('refuses a derive of a reclaimed source as gone, with the code a download of it returns', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    [$source] = derivable($ravi, $raviId, $cid);

    // Reclaimed between the deriver's last render and the request.
    DB::table('attachments')->where('id', $source->id)
        ->update(['storage_key' => null, 'evicted_at' => now()]);

    Media::derive($asha, $source->id)
        ->assertStatus(410)
        ->assertJsonPath('error.code', 'attachment_evicted');

    // No row was created, so no row exists anywhere pointing at reclaimed bytes.
    expect(DB::table('attachments')->count())->toBe(1);
});

it('tells a stranger nothing about a reclaimed attachment they cannot read', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    [$source] = derivable($ravi, $raviId, $cid);

    DB::table('attachments')->where('id', $source->id)
        ->update(['storage_key' => null, 'evicted_at' => now()]);

    ['token' => $stranger] = signIn('kiran@example.com', 'kiran_s', 'Pixel 7');

    // `410` is reachable only by a caller who could already read the bytes. Otherwise it is an
    // oracle for what other people have uploaded.
    $refusal = Media::derive($stranger, $source->id)
        ->assertStatus(404)
        ->assertJsonPath('error.code', 'attachment_not_found')
        ->getContent();

    expect($refusal)->toBe(Media::derive($stranger, 999_999)->getContent());
});

/* An abandoned forward expires on the ordinary schedule */

it('collects a derived row abandoned past the orphan ttl and leaves the source s file alone', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    [$source] = derivable($ravi, $raviId, $cid);

    $derivedId = (int) Media::derive($asha, $source->id)->assertStatus(201)->json('attachment.id');

    // The user opened the forward sheet and never sent. Aged past the outbox's own 24-hour
    // expiry, which is the same number and the same reason.
    DB::table('attachments')->where('id', $derivedId)->update(['created_at' => now()->subHours(25)]);

    test()->artisan('skein:sweep-media')->assertSuccessful();

    // The row goes -- it has no seq, no message and no client that has ever heard of it -- and
    // the FILE STAYS, because the source still names it.
    expect(Media::row($derivedId))->toBeNull();

    $original = Media::row((int) $source->id);

    expect($original->storage_key)->not->toBeNull()
        ->and(Sweeps::disk()->exists($original->storage_key))->toBeTrue()
        ->and(Sweeps::disk()->exists($original->thumb_key))->toBeTrue();

    // And the source's own download still works, which is the property the assertions above
    // are only a proxy for.
    test()->withToken($ravi)->get("/api/v1/attachments/{$source->id}")->assertOk();
});
