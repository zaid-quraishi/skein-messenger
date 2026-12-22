<?php

declare(strict_types=1);

use App\Models\Attachment;
use App\Support\Preview;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Tests\Feature\Attachments\MediaFixtures as Fx;
use Tests\Support\Download;
use Tests\Support\Media;

beforeEach(function (): void {
    Storage::fake('local');
});

it('walks a GIF, keeping only the loop extension and both frames, and dropping bytes after the trailer', function () {
    ['token' => $token] = signIn();

    $response = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::gifWithEveryMetadataShape(), 'party.gif', 'image/gif'),
        Fx::thumb(),
    )->assertCreated();

    expect($response->json('attachment.kind'))->toBe('image');
    expect($response->json('attachment.mime'))->toBe('image/gif');
    expect($response->json('attachment.animated'))->toBeTrue();
    expect($response->json('attachment.width'))->toBe(4);
    expect($response->json('attachment.height'))->toBe(4);

    $stored = Attachment::query()->firstOrFail();
    $bytes = Fx::disk()->get($stored->storage_key);

    // Nothing decoded, only re-assembled: the comment and both non-loop application extensions
    // are gone, the loop extension and both frames survive untouched, and the trailing garbage
    // after `0x3B` never made it in. That is exactly the "clean" file
    // `gifWithEveryMetadataShapeStripped` composes from the same primitives.
    expect($bytes)->toBe(Fx::gifWithEveryMetadataShapeStripped());

    expect($bytes)->not->toContain('not part of the animation')
        ->and($bytes)->not->toContain('XMP DataXMP')
        ->and($bytes)->not->toContain('ICCRGBG1012')
        ->and($bytes)->toContain('NETSCAPE2.0')
        ->and($bytes)->not->toContain('-- not part of the file --');
});

it('strips EXIF, XMP and an ICC profile from an animated WebP and clears their VP8X bits', function () {
    ['token' => $token] = signIn();

    $response = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::animatedWebpWithMetadata(8, 8), 'party.webp', 'image/webp'),
        Fx::thumb(),
    )->assertCreated();

    expect($response->json('attachment.kind'))->toBe('image');
    expect($response->json('attachment.mime'))->toBe('image/webp');
    expect($response->json('attachment.animated'))->toBeTrue();
    expect($response->json('attachment.width'))->toBe(8);
    expect($response->json('attachment.height'))->toBe(8);

    $stored = Attachment::query()->firstOrFail();
    $bytes = Fx::disk()->get($stored->storage_key);

    expect(substr($bytes, 0, 4))->toBe('RIFF')
        ->and(substr($bytes, 8, 4))->toBe('WEBP')
        // The RIFF size is rewritten to match what actually remains.
        ->and(unpack('V', substr($bytes, 4, 4))[1])->toBe(strlen($bytes) - 8);

    // Every ANMF frame kept: two, exactly as sent, byte for byte.
    expect(substr_count($bytes, 'ANMF'))->toBe(2);

    // The three metadata chunks are gone entirely.
    expect($bytes)->not->toContain('ICCP')
        ->and($bytes)->not->toContain('EXIF')
        ->and($bytes)->not->toContain('XMP ');

    // The VP8X flags byte (file offset 20) lost the ICC (0x20), EXIF (0x08) and XMP (0x04)
    // bits -- only the animation bit (0x02) remains.
    expect(ord($bytes[20]))->toBe(0x02);
});

it('refuses a truncated GIF, writing nothing', function () {
    ['token' => $token] = signIn();

    Fx::post($token, Fx::meta('image'), Fx::upload(Fx::truncatedGif(), 'broken.gif', 'image/gif'), Fx::thumb())
        ->assertStatus(422)
        ->assertJsonPath('error.fields.file', ['undecodable']);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('refuses a WebP frame that falls outside its canvas, writing nothing', function () {
    ['token' => $token] = signIn();

    Fx::post($token, Fx::meta('image'), Fx::upload(Fx::webpFrameOutsideCanvas(), 'oob.webp', 'image/webp'), Fx::thumb())
        ->assertStatus(422)
        ->assertJsonPath('error.fields.file', ['undecodable']);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('refuses a GIF frame that falls outside its logical screen, writing nothing', function () {
    ['token' => $token] = signIn();

    Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::gifFrameOutsideScreen(), 'oob.gif', 'image/gif'),
        Fx::thumb(),
    )
        ->assertStatus(422)
        ->assertJsonPath('error.fields.file', ['undecodable']);

    expect(Attachment::count())->toBe(0);
});

it('refuses a GIF with a zero-sized logical screen, writing nothing', function () {
    ['token' => $token] = signIn();

    Fx::post($token, Fx::meta('image'), Fx::upload(Fx::zeroScreenGif(), 'empty.gif', 'image/gif'), Fx::thumb())
        ->assertStatus(422)
        ->assertJsonPath('error.fields.file', ['undecodable']);

    expect(Attachment::count())->toBe(0);
});

it('refuses an animated image over 2048px on its longest edge, and the original flag does not lift it', function () {
    ['token' => $token] = signIn();

    Fx::post(
        $token,
        Fx::meta('image', ['original' => true]),
        Fx::upload(Fx::oversizedGif(), 'huge.gif', 'image/gif'),
        Fx::thumb(),
    )
        ->assertStatus(422)
        ->assertJsonPath('error.fields.file', ['too_many_pixels']);

    expect(Attachment::count())->toBe(0);
});

it('appends a missing GIF trailer rather than refusing it', function () {
    ['token' => $token] = signIn();

    $gif = Fx::gifWithoutTrailer();

    $response = Fx::post($token, Fx::meta('image'), Fx::upload($gif, 'notrailer.gif', 'image/gif'), Fx::thumb())
        ->assertCreated();

    expect($response->json('attachment.animated'))->toBeTrue();

    $stored = Attachment::query()->firstOrFail();
    $bytes = Fx::disk()->get($stored->storage_key);

    expect($bytes)->toBe($gif."\x3B");
});

it('stores a one-frame GIF as an image that is not animated', function () {
    ['token' => $token] = signIn();

    $response = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::oneFrameGif(), 'still.gif', 'image/gif'),
        Fx::thumb(),
    )->assertCreated();

    expect($response->json('attachment.kind'))->toBe('image');
    expect($response->json('attachment.animated'))->toBeFalse();
});

it('records the logical screen as the stored dimensions, not the one frame inside it', function () {
    ['token' => $token] = signIn();

    $response = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::gifWithScreenLargerThanFrame(), 'screen.gif', 'image/gif'),
        Fx::thumb(),
    )->assertCreated();

    expect($response->json('attachment.width'))->toBe(10);
    expect($response->json('attachment.height'))->toBe(8);
});

it('takes the ordinary re-encode path for an APNG, storing a still PNG', function () {
    ['token' => $token] = signIn();

    $response = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::apng(64, 48), 'anim.png', 'image/png'),
        Fx::thumb(),
    )->assertCreated();

    expect($response->json('attachment.mime'))->toBe('image/png');
    expect($response->json('attachment.animated'))->toBeFalse();

    $stored = Attachment::query()->firstOrFail();
    $bytes = Fx::disk()->get($stored->storage_key);

    // Re-encoded: GD's own PNG signature and no `acTL` chunk name survives the
    // decode-and-encode round trip that dropped it along with every other ancillary chunk.
    expect(substr($bytes, 0, 8))->toBe("\x89PNG\r\n\x1A\n");
    expect($bytes)->not->toContain('acTL');
});

it('takes the ordinary re-encode path for a still WebP that merely declares a VP8X chunk', function () {
    ['token' => $token] = signIn();

    $response = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::webpWithAlpha(8, 8), 'still.webp', 'image/webp'),
        Fx::thumb(),
    )->assertCreated();

    expect($response->json('attachment.mime'))->toBe('image/webp');
    expect($response->json('attachment.animated'))->toBeFalse();
});

it('keeps a fully transparent corner in a WebP original and its thumbnail after the re-encode', function () {
    ['token' => $token] = signIn();

    $webp = Fx::webpWithAlpha(40, 30);

    $response = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload($webp, 'alpha.webp', 'image/webp'),
        Fx::upload(Fx::webpWithAlpha(64, 48), 'thumb.webp', 'image/webp'),
    )->assertCreated();

    expect($response->json('attachment.mime'))->toBe('image/webp');

    $stored = Attachment::query()->firstOrFail();

    $original = imagecreatefromstring(Fx::disk()->get($stored->storage_key));
    $thumbnail = imagecreatefromstring(Fx::disk()->get($stored->thumb_key));

    // The fixture's LEFT half is the transparent one (`webpWithAlpha()`, built the same way
    // `pngWithAlpha()` is): the top-left corner in both.
    $originalCorner = imagecolorat($original, 0, 0);
    $thumbnailCorner = imagecolorat($thumbnail, 0, 0);

    expect(($originalCorner >> 24) & 0x7F)->toBe(127); // GD alpha: 127 = fully transparent
    expect(($thumbnailCorner >> 24) & 0x7F)->toBe(127);
});

it('accepts borderless on a small still image', function () {
    ['token' => $token] = signIn();

    $response = Fx::post(
        $token,
        Fx::meta('image', ['borderless' => true]),
        Fx::upload(Fx::png(200, 200), 'sticker.png', 'image/png'),
        Fx::thumb(),
    )->assertCreated();

    expect($response->json('attachment.borderless'))->toBeTrue();
});

it('refuses borderless on an image over 1024px on its longest edge', function () {
    ['token' => $token] = signIn();

    Fx::post(
        $token,
        Fx::meta('image', ['borderless' => true]),
        Fx::upload(Fx::png(1025, 200), 'toobig.png', 'image/png'),
        Fx::thumb(),
    )
        ->assertStatus(422)
        ->assertJsonPath('error.fields.borderless', ['not_permitted']);

    expect(Attachment::count())->toBe(0);
});

it('refuses borderless on a non-image kind', function () {
    ['token' => $token] = signIn();

    Fx::post(
        $token,
        Fx::meta('document', ['borderless' => true]),
        Fx::upload(Fx::pdf(), 'card.pdf'),
    )
        ->assertStatus(422)
        ->assertJsonPath('error.fields.borderless', ['not_permitted']);

    expect(Attachment::count())->toBe(0);
});

it('refuses a non-boolean borderless, naming the field it actually got wrong', function () {
    ['token' => $token] = signIn();

    Fx::post(
        $token,
        Fx::meta('image', ['borderless' => 'yes']),
        Fx::upload(Fx::png(40, 30), 'x.png'),
        Fx::thumb(),
    )
        ->assertStatus(422)
        ->assertJsonPath('error.fields.borderless', ['invalid']);

    expect(Attachment::count())->toBe(0);
});

it('still refuses a non-boolean original, naming original and not borderless', function () {
    ['token' => $token] = signIn();

    Fx::post(
        $token,
        Fx::meta('image', ['original' => 'yes']),
        Fx::upload(Fx::png(40, 30), 'x.png'),
        Fx::thumb(),
    )
        ->assertStatus(422)
        ->assertJsonPath('error.fields.original', ['invalid']);
});

/* The wire, the preview marker, the caption refusal and forwarding */

it('always carries animated and borderless on the wire, on every row', function () {
    ['token' => $token] = signIn();

    $video = Fx::post(
        $token,
        Fx::meta('video', ['width' => 100, 'height' => 100, 'duration_ms' => 1000]),
        Fx::upload(Fx::mp4Video(), 'clip.mp4', 'video/mp4'),
        Fx::thumb(),
    )->assertCreated()->json('attachment');

    expect($video)->toHaveKeys(['animated', 'borderless'])
        ->and($video['animated'])->toBeFalse()
        ->and($video['borderless'])->toBeFalse();
});

it('previews an animated media message with the gif marker, alone and with a caption', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $plain = Media::attachment($raviId, 'image', ['animated' => true]);
    $ack = Media::send($ravi, $cid, $plain->id)->assertStatus(201);

    // The send ack's embedded attachment is `MessageSerialiser::attachmentFor()`'s RAW-SQL
    // path (`attachmentsFor()`), the OTHER producer of `MessageSerialiser::attachment()`
    // besides the upload response's Eloquent model -- and Postgres booleans read through raw
    // `DB::select()` must cast to true/false correctly, not to PHP's
    // truthy-any-non-empty-string reading of a literal `"f"`.
    expect($ack->json('d.attachment.animated'))->toBeTrue();
    expect($ack->json('d.attachment.borderless'))->toBeFalse();

    expect(DB::table('conversations')->find($cid)->last_message_preview)->toBe(Preview::GIF);

    $captioned = Media::attachment($raviId, 'image', ['animated' => true]);
    Media::send($ravi, $cid, $captioned->id, d: ['body' => 'look at this'])->assertStatus(201);

    expect(DB::table('conversations')->find($cid)->last_message_preview)
        ->toBe(Preview::GIF.' look at this');
});

it('refuses a caption on a borderless send and previews it with the sticker marker', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId, 'image', ['borderless' => true]);
    $before = Media::conversationState($cid);

    Media::send($ravi, $cid, $attachment->id, d: ['body' => 'nope'])
        ->assertStatus(422)
        ->assertJsonPath('error.fields.body', ['not_permitted']);

    expect(Media::conversationState($cid))->toBe($before);
    expect(DB::table('attachments')->find($attachment->id)->message_id)->toBeNull();

    Media::send($ravi, $cid, $attachment->id)->assertStatus(201);

    expect(DB::table('conversations')->find($cid)->last_message_preview)
        ->toBe(Preview::MARKER.'sticker');
});

it('refuses to edit a message whose attachment is borderless, as it refuses a sticker', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId, 'image', ['borderless' => true]);
    $messageId = (int) Media::send($ravi, $cid, $attachment->id)->assertStatus(201)->json('d.message_id');

    $revBefore = (int) DB::table('conversations')->find($cid)->last_rev;

    test()->withToken($ravi)->patchJson("/api/v1/messages/{$messageId}", ['d' => ['body' => 'nope']])
        ->assertStatus(404)
        ->assertJsonPath('error.code', 'not_found');

    expect((int) DB::table('conversations')->find($cid)->last_rev)->toBe($revBefore)
        ->and(DB::table('messages')->find($messageId)->body)->toBeNull();
});

it('recomputes an animated caption edit to the same gif marker the send already used', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId, 'image', ['animated' => true]);
    $messageId = (int) Media::send($ravi, $cid, $attachment->id)->assertStatus(201)->json('d.message_id');

    expect(DB::table('conversations')->find($cid)->last_message_preview)->toBe(Preview::GIF);

    test()->withToken($ravi)->patchJson("/api/v1/messages/{$messageId}", ['d' => ['body' => 'edited']])
        ->assertOk();

    expect(DB::table('conversations')->find($cid)->last_message_preview)->toBe(Preview::GIF.' edited');
});

it('carries the flags through a forward, so a forwarded GIF still animates and a forwarded sticker still has no frame', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    $gif = Media::attachment($raviId, 'image', ['animated' => true]);
    Media::send($ravi, $cid, $gif->id)->assertStatus(201);

    $derivedGif = Media::derive($asha, $gif->id)->assertStatus(201)->json('attachment');

    expect($derivedGif['animated'])->toBeTrue();
    expect($derivedGif['borderless'])->toBeFalse();

    $sticker = Media::attachment($raviId, 'image', ['borderless' => true]);
    Media::send($ravi, $cid, $sticker->id)->assertStatus(201);

    $derivedSticker = Media::derive($asha, $sticker->id)->assertStatus(201)->json('attachment');

    expect($derivedSticker['borderless'])->toBeTrue();
    expect($derivedSticker['animated'])->toBeFalse();
});

it('still serves an old document-kind GIF row exactly as a document', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    config(['skein.media.accel' => false]);

    $old = Media::attachment($raviId, 'document', [
        'mime' => 'image/gif',
        'filename' => null,
    ]);
    Download::place($old, Fx::animatedGif());

    Media::send($ravi, $cid, $old->id)->assertStatus(201);

    $response = Download::original($ravi, $old->id)->assertOk();

    expect($response->headers->get('Content-Type'))->toBe('image/gif')
        ->and($response->headers->get('Content-Disposition'))->toStartWith('attachment')
        ->and((string) $response->streamedContent())->toBe(Fx::animatedGif());
});
