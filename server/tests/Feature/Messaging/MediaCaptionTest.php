<?php

declare(strict_types=1);

use App\Support\Preview;
use Illuminate\Support\Facades\DB;
use Tests\Support\Media;

it('stores a caption as the body and normalises it exactly as a text body', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);

    $response = Media::send($ravi, $cid, $attachment->id, d: [
        'body' => "  cafe\u{0301}\r\nsecond\u{0002}  ",
    ])->assertStatus(201);

    $message = DB::table('messages')->find($response->json('d.message_id'));

    expect($message->body)->toBe("caf\u{00E9}\nsecond")
        ->and($message->type)->toBe('media')
        ->and((int) DB::table('attachments')->find($attachment->id)->message_id)
        ->toBe((int) $message->id);
});

it('stores an absent, empty, whitespace-only or zero-width-only caption as absent', function (mixed $caption) {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);

    $d = $caption === 'OMIT' ? [] : ['body' => $caption];

    $response = Media::send($ravi, $cid, $attachment->id, d: $d)->assertStatus(201);

    expect(DB::table('messages')->find($response->json('d.message_id'))->body)->toBeNull()
        // Absent, not the empty string -- one value for one state.
        ->and(DB::table('conversations')->find($cid)->last_message_preview)->toBe(Preview::IMAGE);
})->with([
    'omitted' => ['OMIT'],
    'null' => [null],
    'empty' => [''],
    'whitespace only' => ["  \n\t "],
    'zero width only' => ["\u{200B}\u{200D}\u{FEFF}"],
]);

it('accepts a caption of exactly 4096 code points and rejects 4097 without truncating', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $ok = Media::attachment($raviId);
    $tooLong = Media::attachment($raviId);

    $accepted = Media::send($ravi, $cid, $ok->id, d: ['body' => str_repeat('a', 4096)])
        ->assertStatus(201);

    expect(mb_strlen((string) DB::table('messages')->find($accepted->json('d.message_id'))->body, 'UTF-8'))
        ->toBe(4096);

    $before = Media::conversationState($cid);

    Media::send($ravi, $cid, $tooLong->id, d: ['body' => str_repeat('a', 4097)])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.body', ['too_long']);

    // No truncated message, no seq, and the attachment is still bindable.
    expect(Media::conversationState($cid))->toBe($before)
        ->and(DB::table('attachments')->find($tooLong->id)->message_id)->toBeNull();
});

it('rejects a voice send carrying any body at all', function (string $body) {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $voice = Media::attachment($raviId, 'voice');
    $before = Media::conversationState($cid);

    Media::send($ravi, $cid, $voice->id, type: 'voice', d: ['body' => $body])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.body', ['not_permitted']);

    expect(Media::conversationState($cid))->toBe($before)
        ->and(DB::table('attachments')->find($voice->id)->message_id)->toBeNull();
})->with([
    'prose' => ['listen to this'],
    // A single character is the smallest body that survives the framework's global
    // `TrimStrings` + `ConvertEmptyStringsToNull`. A whitespace-only value is deliberately NOT
    // a case here: it reaches the action as `null`, so "carried whitespace" and "carried
    // nothing" are one state by the time any rule of ours can see them, and asserting a
    // distinction the request pipeline has already erased would be asserting a ritual.
    'one character' => ['.'],
]);

it('previews a captioned media message as the kind marker followed by the caption', function (
    string $kind,
    string $marker,
) {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId, $kind);

    Media::send($ravi, $cid, $attachment->id, d: ['body' => 'on the roof'])->assertStatus(201);

    expect(DB::table('conversations')->find($cid)->last_message_preview)
        ->toBe($marker.' on the roof');
})->with([
    'image' => ['image', Preview::IMAGE],
    'video' => ['video', Preview::VIDEO],
    'document' => ['document', Preview::DOCUMENT],
]);

it('previews an uncaptioned media message and a voice note as the marker alone', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    Media::send($ravi, $cid, Media::attachment($raviId, 'document')->id)->assertStatus(201);

    $document = DB::table('conversations')->find($cid)->last_message_preview;

    Media::send($ravi, $cid, Media::attachment($raviId, 'voice')->id, type: 'voice')->assertStatus(201);

    $voice = DB::table('conversations')->find($cid)->last_message_preview;

    expect($document)->toBe(Preview::DOCUMENT)
        ->and($voice)->toBe(Preview::VOICE)
        // Nothing derived from the attachment: no byte count, no dimension, no duration, no
        // identifier, no storage location, no filename.
        ->and($document)->not->toContain('1200000')
        ->and($voice)->not->toContain('90000');
});

it('truncates a captioned preview under the same rule a text preview obeys', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $cap = (int) config('skein.preview_max_chars');

    Media::send($ravi, $cid, Media::attachment($raviId)->id, d: [
        'body' => str_repeat('x', $cap * 2)."\nsecond line",
    ])->assertStatus(201);

    $preview = (string) DB::table('conversations')->find($cid)->last_message_preview;

    expect(mb_strlen($preview, 'UTF-8'))->toBe($cap)
        ->and($preview)->toStartWith(Preview::IMAGE.' ')
        // One line: a chat-list row is one line, marker or no marker.
        ->and($preview)->not->toContain("\n");
});

it('leaves an older message alone and keeps a marker preview across an eviction', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);

    Media::send($ravi, $cid, $attachment->id, d: ['body' => 'sunset'])->assertStatus(201);

    $before = Media::conversationState($cid);

    // Eviction changes the attachment and nothing about the conversation: it allocates no rev,
    // reorders no chat list, and rewrites no preview.
    DB::table('attachments')->where('id', $attachment->id)
        ->update(['storage_key' => null, 'evicted_at' => now()]);

    expect(Media::conversationState($cid))->toBe($before)
        ->and($before['last_message_preview'])->toBe(Preview::IMAGE.' sunset');
});

it('composes the voice marker identically whether it is written as a constant or by kind', function () {
    // `forKind()` composes rather than switching, so the four markers cannot drift from the
    // constants that name them.
    expect(Preview::forKind('voice'))->toBe(Preview::VOICE)
        ->and(Preview::forKind('image'))->toBe(Preview::IMAGE)
        ->and(Preview::forKind('video'))->toBe(Preview::VIDEO)
        ->and(Preview::forKind('document'))->toBe(Preview::DOCUMENT)
        // Byte-identical whatever the sending client's locale: nothing in the composition
        // reads a locale, a translator, or a request header.
        ->and(Preview::forKind('image'))->toBe("\u{0001}image");
});
