<?php

declare(strict_types=1);

use App\Models\Attachment;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Tests\Feature\Attachments\MediaFixtures as Fx;

/*
 * Per-kind caps, and the voice bounds
 *
 * The caps exist so that one message cannot consume a meaningful slice of the 30 GB budget, and
 * they are the server's regardless of any check a client performed first.
 */

const MB = 1_000_000;

beforeEach(function (): void {
    Storage::fake('local');
});

it('accepts an image of exactly ten megabytes', function () {
    ['token' => $token] = signIn();

    $response = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::uploadOfSize(Fx::jpeg(600, 400), 10 * MB, 'p.jpg'),
        Fx::thumb(),
    )->assertCreated();

    expect($response->json('attachment.kind'))->toBe('image');

    // Exactly at the cap is accepted -- and what is RECORDED is the stored file, which the
    // re-encode made far smaller than the 10 MB that arrived.
    expect($response->json('attachment.size'))->toBeLessThan(10 * MB);
    expect((int) Attachment::query()->firstOrFail()->size)
        ->toBe(Fx::disk()->size(Attachment::query()->firstOrFail()->storage_key));
});

it('refuses an image one byte over the cap, naming the kind and the cap', function () {
    ['token' => $token] = signIn();

    $response = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::uploadOfSize(Fx::jpeg(600, 400), (10 * MB) + 1, 'p.jpg'),
        Fx::thumb(),
    )->assertStatus(413);

    $response->assertJsonPath('error.code', 'attachment_too_large')
        ->assertJsonPath('error.fields.kind', 'image')
        ->assertJsonPath('error.fields.cap_bytes', 10 * MB)
        // Permanent, never retryable: identical bytes against a fixed cap can only fail
        // identically, so the client's outbox fails the message rather than retrying it.
        ->assertJsonPath('error.retry_after', null);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('gives each kind its own cap', function () {
    ['token' => $token] = signIn();

    // A 20 MB video and a 20 MB document are both comfortably inside 25 MB.
    Fx::post(
        $token,
        Fx::meta('video'),
        Fx::uploadOfSize(Fx::mp4Video(), 20 * MB, 'clip.mp4'),
        Fx::thumb(),
    )->assertCreated();

    Fx::post($token, Fx::meta('document'), Fx::uploadOfSize(Fx::pdf(), 20 * MB, 'big.pdf'))
        ->assertCreated();

    // A 26 MB video is over its own 25 MB cap...
    Fx::post(
        $token,
        Fx::meta('video'),
        Fx::uploadOfSize(Fx::mp4Video(), 26 * MB, 'clip.mp4'),
        Fx::thumb(),
    )
        ->assertStatus(413)
        ->assertJsonPath('error.fields.kind', 'video')
        ->assertJsonPath('error.fields.cap_bytes', 25 * MB);

    // ...and a 4 MB voice note is over its 3 MB one, which is a different number reported by
    // the same code.
    Fx::post(
        $token,
        Fx::meta('voice', ['duration_ms' => 60_000]),
        Fx::uploadOfSize(Fx::oggOpus(), 4 * MB, 'note.ogg'),
    )
        ->assertStatus(413)
        ->assertJsonPath('error.fields.kind', 'voice')
        ->assertJsonPath('error.fields.cap_bytes', 3 * MB);

    // Two accepted, two refused, and nothing written for the refusals: one original per
    // accepted upload plus the video's thumbnail.
    expect(Attachment::count())->toBe(2);
    expect(Fx::storedFiles())->toHaveCount(3);
});

it('cannot be talked past the cap by a declared length', function () {
    ['token' => $token] = signIn();

    $file = Fx::uploadOfSize(Fx::jpeg(600, 400), 12 * MB, 'p.jpg');

    Fx::request()
        ->withToken($token)
        ->withHeader('Content-Length', (string) MB)
        ->post('/api/v1/attachments', [
            'meta' => json_encode(Fx::meta('image')),
            'file' => $file,
            'thumb' => Fx::thumb(),
        ])
        ->assertStatus(413)
        ->assertJsonPath('error.fields.kind', 'image')
        ->assertJsonPath('error.fields.cap_bytes', 10 * MB);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('does not count the thumbnail against the original cap', function () {
    ['token' => $token] = signIn();

    // 10 MB exactly, plus a 60 KB thumbnail: 10 MB + 60 KB is over the cap and the upload is
    // accepted, because the thumbnail is bounded separately.
    $thumb = Fx::uploadOfSize(Fx::jpeg(480, 360), 60 * 1024, 'thumb.jpg');

    $response = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::uploadOfSize(Fx::jpeg(600, 400), 10 * MB, 'p.jpg'),
        $thumb,
    )->assertCreated();

    $attachment = Attachment::query()->findOrFail($response->json('attachment.id'));

    expect($attachment->thumb_key)->not->toBeNull();
    // The thumbnail's bytes are not in `size`, so the budget never sums them.
    expect((int) $attachment->size)->toBe(Fx::disk()->size($attachment->storage_key));
});

/* Voice notes: bounded by duration, size and container */

it('accepts a ninety-second Ogg Opus recording and stores it unchanged', function () {
    ['token' => $token] = signIn();

    $upload = Fx::uploadOfSize(Fx::oggOpus(), 220 * 1024, 'note.ogg');
    $sent = (string) file_get_contents($upload->getRealPath());

    $response = Fx::post($token, Fx::meta('voice', ['duration_ms' => 90_000]), $upload)->assertCreated();

    expect($response->json('attachment.kind'))->toBe('voice');
    expect($response->json('attachment.mime'))->toBe('audio/ogg');
    expect($response->json('attachment.duration_ms'))->toBe(90_000);
    expect($response->json('attachment.width'))->toBeNull();
    expect($response->json('attachment.blurhash'))->toBeNull();

    $attachment = Attachment::query()->firstOrFail();

    // Byte-identical. No transcode, no remux, no metadata rewrite: the deployment target has
    // no media toolchain and does not pretend to.
    expect(Fx::disk()->get($attachment->storage_key))->toBe($sent);
    expect((int) $attachment->size)->toBe(220 * 1024);
    expect($attachment->thumb_key)->toBeNull();
});

it('accepts an AAC recording in an MP4 container from an older device without remuxing it', function () {
    ['token' => $token] = signIn();

    // A device below API 26 has no Ogg recorder; it records AAC in MP4, which libmagic spells
    // `audio/x-m4a` and the pipeline records as `audio/mp4`.
    $upload = Fx::uploadOfSize(Fx::mp4Audio(), 180 * 1024, 'note.m4a');
    $sent = (string) file_get_contents($upload->getRealPath());

    $response = Fx::post($token, Fx::meta('voice', ['duration_ms' => 45_000]), $upload)->assertCreated();

    expect($response->json('attachment.kind'))->toBe('voice');
    expect($response->json('attachment.mime'))->toBe('audio/mp4');

    expect(Fx::disk()->get(Attachment::query()->firstOrFail()->storage_key))->toBe($sent);
});

it('refuses a declared duration over five minutes whatever the file size', function () {
    ['token' => $token] = signIn();

    // 500 KB is nowhere near the 3 MB cap. The duration alone refuses it.
    Fx::post(
        $token,
        Fx::meta('voice', ['duration_ms' => 400_000]),
        Fx::uploadOfSize(Fx::oggOpus(), 500 * 1024, 'note.ogg'),
    )
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.duration_ms', ['too_long']);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('refuses a voice upload carrying no duration', function () {
    ['token' => $token] = signIn();

    // Without this rule the derivation would silently downgrade it to a document -- deriving
    // `voice` needs a duration -- and the user would get a file attachment where they recorded
    // a voice note.
    Fx::post($token, ['upload_key' => (string) Str::uuid(), 'kind' => 'voice'], Fx::upload(Fx::oggOpus(), 'note.ogg'))
        ->assertStatus(422)
        ->assertJsonPath('error.fields.duration_ms', ['required']);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('makes the same audio bytes a voice note or a document according to the declaration alone', function () {
    ['token' => $token] = signIn();

    $bytes = Fx::oggOpus();

    $voice = Fx::post($token, Fx::meta('voice', ['duration_ms' => 30_000]), Fx::upload($bytes, 'note.ogg'))
        ->assertCreated();

    $document = Fx::post($token, Fx::meta('document'), Fx::upload($bytes, 'note.ogg'))
        ->assertCreated();

    expect($voice->json('attachment.kind'))->toBe('voice');
    expect($document->json('attachment.kind'))->toBe('document');

    // The document carries no duration and is not subject to the voice caps.
    expect($document->json('attachment.duration_ms'))->toBeNull();
    expect($voice->json('attachment.duration_ms'))->toBe(30_000);

    // Two distinct attachments over identical bytes, both stored.
    expect(Attachment::count())->toBe(2);

    // The document's cap is 25 MB, not 3 MB: 4 MB of the same bytes is accepted as a document
    // and would have been refused as a voice note.
    Fx::post($token, Fx::meta('document'), Fx::uploadOfSize($bytes, 4 * MB, 'note.ogg'))
        ->assertCreated();
});

it('makes an MP3 a document under the document cap, never a voice note', function () {
    ['token' => $token] = signIn();

    // Declared `voice` and supplied a duration. The container is not one of the two the
    // recorder produces, so it is a document rather than a refusal -- a user who wants to send
    // a recording in another format still can.
    $response = Fx::post(
        $token,
        Fx::meta('voice', ['duration_ms' => 120_000]),
        Fx::uploadOfSize(Fx::mp3(), 4 * MB, 'song.mp3'),
    )->assertCreated();

    expect($response->json('attachment.kind'))->toBe('document');
    expect($response->json('attachment.mime'))->toBe('audio/mpeg');
    expect($response->json('attachment.duration_ms'))->toBeNull();
});
