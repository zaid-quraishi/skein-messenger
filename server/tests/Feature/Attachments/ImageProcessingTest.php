<?php

declare(strict_types=1);

use App\Models\Attachment;
use Illuminate\Support\Facades\Storage;
use Tests\Feature\Attachments\MediaFixtures as Fx;

/* Image processing: orientation, bounds, and the metadata strip */

beforeEach(function (): void {
    Storage::fake('local');
});

it('stores a photograph carrying GPS coordinates without them, and its thumbnail without them either', function () {
    ['token' => $token] = signIn();

    $original = Fx::jpegWithExif(1200, 900);
    $thumb = Fx::jpegWithExif(400, 300);

    // The fixture really does carry all four facts. Without this the test could pass against a
    // JPEG that never had them.
    $before = Fx::exifOf($original);
    expect($before)->toHaveKeys(['GPSLatitude', 'GPSLongitude', 'Make', 'Model', 'DateTimeOriginal']);
    expect($before['UndefinedTag:0xA431'])->toBe('SN-4471-EXIF');
    expect(Fx::exifOf($thumb))->toHaveKey('GPSLatitude');

    $response = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::uploadOfSize($original, 3 * 1024 * 1024, 'holiday.jpg'),
        Fx::upload($thumb, 'thumb.jpg', 'image/jpeg'),
    )->assertCreated();

    $attachment = Attachment::query()->findOrFail($response->json('attachment.id'));

    foreach (['storage_key', 'thumb_key'] as $key) {
        $exif = Fx::exifOf(Fx::disk()->get($attachment->{$key}));

        expect($exif)->not->toHaveKey('GPSLatitude', "{$key} leaked a latitude");
        expect($exif)->not->toHaveKey('GPSLongitude', "{$key} leaked a longitude");
        expect($exif)->not->toHaveKey('Make');
        expect($exif)->not->toHaveKey('Model');
        expect($exif)->not->toHaveKey('DateTimeOriginal');
        expect($exif)->not->toHaveKey('UndefinedTag:0xA431');

        // No EXIF and no GPS section at all, not merely no readable tags.
        expect($exif['SectionsFound'] ?? '')->not->toContain('EXIF');
        expect($exif['SectionsFound'] ?? '')->not->toContain('GPS');
    }
});

it('strips metadata even when no resizing was needed', function () {
    ['token' => $token] = signIn();

    $response = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::jpegWithExif(800, 600), 'p.jpg'),
        Fx::thumb(),
    )->assertCreated();

    // Inside 2048 on both edges, so nothing was resized -- and it was still re-encoded, which
    // is the only reason the metadata is gone.
    expect($response->json('attachment.width'))->toBe(800);
    expect($response->json('attachment.height'))->toBe(600);

    $stored = Fx::disk()->get(Attachment::query()->firstOrFail()->storage_key);

    expect(Fx::exifOf($stored))->not->toHaveKey('GPSLatitude');
    expect(getimagesizefromstring($stored)[0])->toBe(800);
});

it('applies the orientation to the pixels before discarding it', function () {
    ['token' => $token] = signIn();

    // Landscape pixels, 400 x 200, plus an Orientation of 6: "rotate 90 degrees clockwise to
    // see the photograph as it was taken". Every portrait iPhone photo looks exactly like this
    // on disk.
    $response = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::jpegWithExif(400, 200, 6), 'portrait.jpg'),
        Fx::thumb(),
    )->assertCreated();

    // The recorded dimensions describe the ROTATED image, so a bubble laid out from the wire
    // row is the right way up before a byte is fetched.
    expect($response->json('attachment.width'))->toBe(200);
    expect($response->json('attachment.height'))->toBe(400);

    $stored = Fx::disk()->get(Attachment::query()->firstOrFail()->storage_key);

    // And so do the pixels, so a viewer that ignores metadata -- which is now every viewer of
    // this file, because there is none -- renders it upright.
    [$width, $height] = getimagesizefromstring($stored);
    expect([$width, $height])->toBe([200, 400]);
    expect(Fx::exifOf($stored))->not->toHaveKey('Orientation');
});

it('bounds an oversized photograph on its longest edge and preserves the ratio', function () {
    ['token' => $token] = signIn();

    $response = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::jpeg(4000, 3000), 'big.jpg'),
        Fx::thumb(),
    )->assertCreated();

    expect($response->json('attachment.width'))->toBe(2048);
    expect($response->json('attachment.height'))->toBe(1536);

    $stored = Fx::disk()->get(Attachment::query()->firstOrFail()->storage_key);
    expect(array_slice(getimagesizefromstring($stored), 0, 2))->toBe([2048, 1536]);
});

it('never upscales a small image', function () {
    ['token' => $token] = signIn();

    $response = Fx::post($token, Fx::meta('image'), Fx::upload(Fx::jpeg(320, 240), 's.jpg'), Fx::thumb())
        ->assertCreated();

    expect($response->json('attachment.width'))->toBe(320);
    expect($response->json('attachment.height'))->toBe(240);
});

it('records the size of the file that was stored, not the one that arrived', function () {
    ['token' => $token] = signIn();

    // 9 MB in, re-encoded to a fraction of it. `size` is the value the eviction budget sums,
    // so recording the pre-processing size would make the budget describe bytes that are not
    // on disk.
    $response = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::uploadOfSize(Fx::jpeg(3000, 2000), 9 * 1024 * 1024, 'big.jpg'),
        Fx::thumb(),
    )->assertCreated();

    $attachment = Attachment::query()->firstOrFail();

    expect((int) $attachment->size)->toBe(Fx::disk()->size($attachment->storage_key));
    expect($response->json('attachment.size'))->toBe((int) $attachment->size);
    expect((int) $attachment->size)->toBeLessThan(9 * 1024 * 1024);
});

it('keeps a PNG a PNG, with its transparency, and a WebP a WebP', function () {
    ['token' => $token] = signIn();

    $png = Fx::post($token, Fx::meta('image'), Fx::upload(Fx::pngWithAlpha(80, 60), 'a.png'), Fx::thumb())
        ->assertCreated();

    expect($png->json('attachment.mime'))->toBe('image/png');

    $stored = Fx::disk()->get(Attachment::query()->findOrFail($png->json('attachment.id'))->storage_key);
    expect(getimagesizefromstring($stored)['mime'])->toBe('image/png');

    // The transparent half survived. An unconditional re-encode to JPEG would have flattened
    // it onto black and made `mime` a lie about the bytes.
    $decoded = imagecreatefromstring($stored);
    expect((imagecolorat($decoded, 5, 5) >> 24) & 0x7F)->toBe(127);

    $webp = Fx::post($token, Fx::meta('image'), Fx::upload(Fx::webp(80, 60), 'a.webp'), Fx::thumb())
        ->assertCreated();

    expect($webp->json('attachment.mime'))->toBe('image/webp');
    expect(getimagesizefromstring(
        Fx::disk()->get(Attachment::query()->findOrFail($webp->json('attachment.id'))->storage_key),
    )['mime'])->toBe('image/webp');
});

it('refuses a truncated JPEG permanently and retains nothing', function () {
    ['token' => $token] = signIn();

    Fx::post($token, Fx::meta('image'), Fx::upload(Fx::truncatedJpeg(), 'broken.jpg'), Fx::thumb())
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        // Permanent, not retryable: identical bytes cannot start decoding later, so the client
        // fails the message rather than retrying them.
        ->assertJsonPath('error.retry_after', null);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('stores a video, a document and a voice note exactly as received', function () {
    ['token' => $token] = signIn();

    $video = Fx::mp4Video();
    $document = Fx::pdf();
    $voice = Fx::oggOpus();

    Fx::post($token, Fx::meta('video'), Fx::upload($video, 'c.mp4'), Fx::thumb())->assertCreated();
    Fx::post($token, Fx::meta('document'), Fx::upload($document, 'd.pdf'))->assertCreated();
    Fx::post($token, Fx::meta('voice'), Fx::upload($voice, 'n.ogg'))->assertCreated();

    // No transcode, no remux, no metadata rewrite: the deployment target has no media
    // toolchain, and the client's dimensions are layout hints recorded beside the bytes rather
    // than checked against them.
    foreach (['video' => $video, 'document' => $document, 'voice' => $voice] as $kind => $bytes) {
        $attachment = Attachment::query()->where('kind', $kind)->firstOrFail();

        expect(Fx::disk()->get($attachment->storage_key))->toBe($bytes, "$kind was rewritten");
        expect((int) $attachment->size)->toBe(strlen($bytes));
    }

    // The video's hints are the client's, recorded verbatim.
    $video = Attachment::query()->where('kind', 'video')->firstOrFail();
    expect([(int) $video->width, (int) $video->height, (int) $video->duration_ms])->toBe([1920, 1080, 12_000]);
});
