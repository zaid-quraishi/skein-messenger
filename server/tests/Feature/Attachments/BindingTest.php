<?php

declare(strict_types=1);

use App\Models\Attachment;
use App\Support\ErrorCode;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;
use Tests\Support\Media;

it('binds the attachment in the same transaction that allocates the seq', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);

    $response = Media::send($ravi, $cid, $attachment->id)->assertStatus(201);

    $messageId = (int) $response->json('d.message_id');

    expect($response->json('d.seq'))->toBe(1)
        ->and($response->json('d.attachment.id'))->toBe((int) $attachment->id)
        ->and($response->json('d.attachment.kind'))->toBe('image')
        ->and($response->json('d.attachment.evicted'))->toBeFalse();

    // There is no state in which the message holds a seq and no binding: the only message at
    // seq 1 is this one, and it is the one the attachment points at.
    $message = DB::table('messages')->find($messageId);

    expect($message->type)->toBe('media')
        ->and((int) $message->seq)->toBe(1)
        ->and((int) DB::table('attachments')->find($attachment->id)->message_id)->toBe($messageId);

    expect(DB::table('messages')
        ->where('conversation_id', $cid)
        ->whereNotIn('id', DB::table('attachments')->whereNotNull('message_id')->pluck('message_id')->all())
        ->where('type', 'media')
        ->count())->toBe(0);
});

it('refuses a second distinct send naming a bound attachment with a conflict that changes nothing', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);
    $first = (int) Media::send($ravi, $cid, $attachment->id)->assertStatus(201)->json('d.message_id');

    $before = Media::conversationState($cid);

    Media::send($ravi, $cid, $attachment->id)
        ->assertStatus(409)
        ->assertJsonPath('error.code', 'attachment_conflict');

    expect(Media::conversationState($cid))->toBe($before)
        // The original binding stands.
        ->and((int) DB::table('attachments')->find($attachment->id)->message_id)->toBe($first);
});

it('resolves a retry of the same send from the dedupe probe rather than reporting a conflict', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);
    $clientId = (string) Str::uuid();

    $first = Media::send($ravi, $cid, $attachment->id, clientId: $clientId)->assertStatus(201);
    $retry = Media::send($ravi, $cid, $attachment->id, clientId: $clientId)->assertStatus(200);

    expect($retry->getContent())->toBe($first->getContent())
        ->and($retry->json('d.message_id'))->toBe($first->json('d.message_id'))
        ->and($retry->json('d.seq'))->toBe($first->json('d.seq'))
        ->and($retry->json('d.created_at'))->toBe($first->json('d.created_at'));

    expect(DB::table('messages')->where('conversation_id', $cid)->count())->toBe(1)
        ->and((int) DB::table('conversations')->find($cid)->last_seq)->toBe(1);
});

it('resolves a retry even after the attachment it named was tombstoned or evicted', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);
    $clientId = (string) Str::uuid();

    $first = Media::send($ravi, $cid, $attachment->id, clientId: $clientId)->assertStatus(201);
    $messageId = (int) $first->json('d.message_id');

    // Every condition the binding gate tests is now false.
    $this->withToken($ravi)->deleteJson("/api/v1/messages/{$messageId}")->assertOk();
    DB::table('attachments')->where('id', $attachment->id)
        ->update(['storage_key' => null, 'evicted_at' => now()]);

    $retry = Media::send($ravi, $cid, $attachment->id, clientId: $clientId)->assertStatus(200);

    expect($retry->json('d.message_id'))->toBe($messageId)
        ->and($retry->json('d.seq'))->toBe($first->json('d.seq'))
        ->and($retry->json('d.created_at'))->toBe($first->json('d.created_at'))
        // The retry re-ran nothing: no second message, no second binding.
        ->and(DB::table('messages')->where('conversation_id', $cid)->count())->toBe(1);
});

it('fails identically for a foreign, a nonexistent and an expired attachment', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $foreign = Media::attachment($ashaId);
    $expired = Media::attachment($raviId, overrides: ['created_at' => now()->subHours(25)]);

    $before = Media::conversationState($cid);

    $responses = [];

    foreach ([$foreign->id, 999999, $expired->id] as $id) {
        $responses[] = Media::send($ravi, $cid, $id)
            ->assertStatus(404)
            ->assertJsonPath('error.code', 'attachment_not_found')
            ->getContent();
    }

    // Identical in classification AND in every field: anything less tells a caller whether an
    // id they do not own exists.
    expect(array_unique($responses))->toHaveCount(1);

    expect(Media::conversationState($cid))->toBe($before)
        ->and(DB::table('attachments')->find($foreign->id)->message_id)->toBeNull()
        ->and(DB::table('attachments')->find($expired->id)->message_id)->toBeNull();
});

it('reports an evicted attachment as gone with the same code a download of it returns', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId, overrides: ['storage_key' => null, 'evicted_at' => now()]);

    $before = Media::conversationState($cid);

    Media::send($ravi, $cid, $attachment->id)
        ->assertStatus(410)
        ->assertJsonPath('error.code', 'attachment_evicted');

    expect(Media::conversationState($cid))->toBe($before);
});

it('refuses a type that disagrees with the kind and leaves the attachment bindable', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $image = Media::attachment($raviId);

    Media::send($ravi, $cid, $image->id, type: 'voice')
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.attachment_id', ['kind_mismatch']);

    $refused = Attachment::query()->find($image->id);

    // Neither was rewritten to match the other, and the refusal left it bindable.
    expect($refused->kind)->toBe('image')
        ->and($refused->message_id)->toBeNull()
        ->and((int) DB::table('conversations')->find($cid)->last_seq)->toBe(0);

    $accepted = Media::send($ravi, $cid, $image->id, type: 'media')->assertStatus(201);

    expect((int) Attachment::query()->find($image->id)->message_id)
        ->toBe((int) $accepted->json('d.message_id'));
});

it('binds a voice note to a voice send and refuses a media send naming it', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $voice = Media::attachment($raviId, 'voice');

    Media::send($ravi, $cid, $voice->id, type: 'media')
        ->assertStatus(422)
        ->assertJsonPath('error.fields.attachment_id', ['kind_mismatch']);

    $response = Media::send($ravi, $cid, $voice->id, type: 'voice')->assertStatus(201);

    expect($response->json('d.attachment.kind'))->toBe('voice')
        ->and($response->json('d.attachment.duration_ms'))->toBe(90_000)
        ->and($response->json('d.attachment.width'))->toBeNull()
        ->and($response->json('d.attachment.height'))->toBeNull()
        ->and($response->json('d.attachment.blurhash'))->toBeNull();
});

it('rejects a governed type carrying no attachment, and a text send carrying one', function (
    mixed $type,
    bool $withAttachment,
    string $field,
    string $rule,
) {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);
    $before = Media::conversationState($cid);

    $payload = ['client_id' => (string) Str::uuid(), 'd' => ['body' => 'hey']];

    if ($type !== 'OMIT') {
        $payload['d']['type'] = $type;
    }

    if ($withAttachment) {
        $payload['d']['attachment_id'] = $attachment->id;
    }

    test()->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/messages", $payload)
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath("error.fields.{$field}", [$rule]);

    expect(Media::conversationState($cid))->toBe($before)
        ->and(DB::table('attachments')->find($attachment->id)->message_id)->toBeNull();
})->with([
    'media with none' => ['media', false, 'attachment_id', 'required'],
    'voice with none' => ['voice', false, 'attachment_id', 'required'],
    'text with one' => ['text', true, 'attachment_id', 'not_permitted'],
    'omitted type with one' => ['OMIT', true, 'attachment_id', 'not_permitted'],
    'system with one' => ['system', true, 'type', 'unsupported'],
    'call is still reserved' => ['call', false, 'type', 'unsupported'],
]);

it('rejects a send naming more than one attachment, binding neither', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $one = Media::attachment($raviId);
    $two = Media::attachment($raviId);

    $before = Media::conversationState($cid);

    Media::send($ravi, $cid, [$one->id, $two->id])
        ->assertStatus(422)
        ->assertJsonPath('error.fields.attachment_id', ['too_many']);

    expect(Media::conversationState($cid))->toBe($before)
        ->and(DB::table('attachments')->find($one->id)->message_id)->toBeNull()
        ->and(DB::table('attachments')->find($two->id)->message_id)->toBeNull();
});

it('classifies every binding failure as permanent so an outbox stops retrying', function () {
    foreach ([
        ErrorCode::AttachmentNotFound,
        ErrorCode::AttachmentConflict,
        ErrorCode::AttachmentEvicted,
        ErrorCode::ValidationFailed,
    ] as $code) {
        expect($code->retryable())->toBeFalse($code->value.' must be permanent');
    }
});

it('carries the attachment on the ack and omits the key entirely on a text send', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId, 'video');

    $media = Media::send($ravi, $cid, $attachment->id)->assertStatus(201);
    $text = send($ravi, $cid, 'hey')->assertStatus(201);

    // `album_id` is always present, null here; `attachment` follows it.
    expect(array_keys($media->json('d')))->toBe([
        'client_id', 'message_id', 'seq', 'rev', 'created_at', 'album_id', 'attachment',
    ]);

    expect($media->json('d.attachment'))->toBe([
        'id' => (int) $attachment->id,
        'kind' => 'video',
        'mime' => 'video/mp4',
        'size' => 8_400_000,
        'width' => 1920,
        'height' => 1080,
        'duration_ms' => 12_000,
        'blurhash' => 'LEHV6nWB2yk8pyo0adR*',
        // Present and null: this row was created by the factory and named nothing, which is
        // the ordinary case for every attachment made before names were recorded and for every
        // kind whose sender chose none.
        'filename' => null,
        'animated' => false,
        'borderless' => false,
        'evicted' => false,
    ]);

    // Absent, not `"attachment": null`.
    expect($text->json('d'))->not->toHaveKey('attachment')
        ->and($text->getContent())->not->toContain('attachment');
});

it('reports an evicted attachment on the ack of a retry without rebinding anything', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);
    $clientId = (string) Str::uuid();

    Media::send($ravi, $cid, $attachment->id, clientId: $clientId)->assertStatus(201);

    DB::table('attachments')->where('id', $attachment->id)
        ->update(['storage_key' => null, 'evicted_at' => now()]);

    $retry = Media::send($ravi, $cid, $attachment->id, clientId: $clientId)->assertStatus(200);

    // Every other field is unchanged from before the reclamation.
    expect($retry->json('d.attachment.evicted'))->toBeTrue()
        ->and($retry->json('d.attachment.size'))->toBe(486_112)
        ->and($retry->json('d.attachment.blurhash'))->toBe('LEHV6nWB2yk8pyo0adR*');
});
