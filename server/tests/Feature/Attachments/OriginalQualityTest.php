<?php

declare(strict_types=1);

use App\Models\Attachment;
use Illuminate\Support\Facades\Storage;
use Tests\Feature\Attachments\MediaFixtures as Fx;

/*
 * Original quality: the bound is suppressed, the re-encode never is
 *
 * The flag suppresses exactly one thing -- `image_max_edge` -- and this file is what makes
 * "exactly one" falsifiable rather than asserted. The dangerous reading of "original quality"
 * is "original bytes", and it fails SILENTLY: the picture looks right and the photographer's
 * home address is inside it. So the privacy assertions here are made against the stored
 * artefacts, read back with `exif_read_data()` AND scanned for the raw APP1 marker, on both the
 * original and its thumbnail, on the flagged path and the unflagged one.
 */

const IMAGE_CAP = 10_000_000;

const EXIF_LEAKS = ['GPSLatitude', 'GPSLongitude', 'Make', 'Model', 'DateTimeOriginal', 'UndefinedTag:0xA431'];

beforeEach(function (): void {
    Storage::fake('local');
});

/**
 * No EXIF via the reader, and no APP1 segment via the bytes. The second check is not
 * redundant: `exif_read_data()` returning nothing would also be the answer for a block it
 * merely failed to parse, and "no location can be recovered" is a claim about the file rather
 * than about one reader of it.
 */
function assertStripped(string $bytes, string $label): void
{
    $exif = Fx::exifOf($bytes);

    foreach (EXIF_LEAKS as $tag) {
        expect($exif)->not->toHaveKey($tag, "{$label} leaked {$tag}");
    }

    expect($exif['SectionsFound'] ?? '')->not->toContain('EXIF', "{$label} kept an EXIF section");
    expect($exif['SectionsFound'] ?? '')->not->toContain('GPS', "{$label} kept a GPS section");
    expect(str_contains($bytes, "Exif\x00\x00"))->toBeFalse("{$label} still carries an APP1/Exif segment");
}

it('stores the flagged upload at full size and the unflagged one bounded, and strips both', function () {
    ['token' => $token] = signIn();

    // 4000 x 3000 landscape PIXELS plus an Orientation of 6 -- "rotate 90 degrees clockwise"
    // -- which is what a portrait photograph off a phone actually looks like on disk. After
    // orientation it is 3000 x 4000.
    $original = Fx::jpegWithExif(4000, 3000, 6);
    $thumb = Fx::jpegWithExif(400, 300);

    $before = Fx::exifOf($original);
    expect($before)->toHaveKeys(['GPSLatitude', 'GPSLongitude', 'Make', 'Model', 'DateTimeOriginal']);
    expect($before['UndefinedTag:0xA431'])->toBe('SN-4471-EXIF');
    expect($before['Orientation'])->toBe(6);
    expect(Fx::exifOf($thumb))->toHaveKey('GPSLatitude');

    $bounded = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload($original, 'holiday.jpg'),
        Fx::upload($thumb, 'thumb.jpg', 'image/jpeg'),
    )->assertCreated();

    // Same bytes, same everything, a fresh `upload_key` from `Fx::meta()` so step 2's dedupe
    // cannot answer this one, and the flag set.
    $full = Fx::post(
        $token,
        Fx::meta('image', ['original' => true]),
        Fx::upload($original, 'holiday.jpg'),
        Fx::upload($thumb, 'thumb.jpg', 'image/jpeg'),
    )->assertCreated();

    // Two distinct attachments: the flag is not a dedupe key, and neither upload answered with
    // the other's row.
    expect($full->json('attachment.id'))->not->toBe($bounded->json('attachment.id'));
    expect(Attachment::count())->toBe(2);

    // The bound, suppressed and not suppressed.
    expect(max($bounded->json('attachment.width'), $bounded->json('attachment.height')))->toBe(2048);
    expect(max($full->json('attachment.width'), $full->json('attachment.height')))->toBe(4000);

    // ...and the recorded dimensions describe the ROTATED image on BOTH paths. Landscape in,
    // portrait out, because `orient()` runs either way.
    expect([$bounded->json('attachment.width'), $bounded->json('attachment.height')])->toBe([1536, 2048]);
    expect([$full->json('attachment.width'), $full->json('attachment.height')])->toBe([3000, 4000]);

    foreach (['bounded' => $bounded, 'full' => $full] as $label => $response) {
        $attachment = Attachment::query()->findOrFail($response->json('attachment.id'));

        $stored = Fx::disk()->get($attachment->storage_key);
        $storedThumb = Fx::disk()->get($attachment->thumb_key);

        assertStripped($stored, "{$label} original");
        assertStripped($storedThumb, "{$label} thumbnail");

        // The pixels agree with the row, so a viewer that ignores metadata -- which is now
        // every viewer of this file, because there is none -- renders it the way the bubble
        // was laid out.
        expect(array_slice(getimagesizefromstring($stored), 0, 2))
            ->toBe([(int) $attachment->width, (int) $attachment->height], "{$label} pixels disagree with the row");

        // Neither path is a passthrough. This is the assertion that fails the day somebody
        // "optimises" the flag into skipping the encode.
        expect($stored)->not->toBe($original, "{$label} stored the uploaded bytes verbatim");
        expect($storedThumb)->not->toBe($thumb, "{$label} stored the uploaded thumbnail verbatim");

        // `size` is the value the eviction budget sums, so it has to describe bytes that are
        // on disk -- on the flagged path too, where there are more of them.
        expect((int) $attachment->size)->toBe(strlen($stored), "{$label} size disagrees with the file");
        expect((int) $attachment->size)->toBe(Fx::disk()->size($attachment->storage_key));
        expect($response->json('attachment.size'))->toBe((int) $attachment->size);
    }

    // Original quality costs more of the budget, which is the arithmetic moving while no rule
    // changes.
    $sizes = Attachment::query()->orderBy('id')->pluck('size')->all();
    expect((int) $sizes[1])->toBeGreaterThan((int) $sizes[0]);
});

it('refuses an oversized original on exactly the terms it would refuse it without the flag', function () {
    ['token' => $token] = signIn();

    $refusal = function (array $meta) use ($token) {
        return Fx::post(
            $token,
            $meta,
            Fx::uploadOfSize(Fx::jpeg(600, 400), IMAGE_CAP + 1, 'p.jpg'),
            Fx::thumb(),
        )->assertStatus(413)->json('error');
    };

    $without = $refusal(Fx::meta('image'));
    $with = $refusal(Fx::meta('image', ['original' => true]));

    expect($with)->toBe($without);
    expect($with['code'])->toBe('attachment_too_large');
    expect($with['fields']['kind'])->toBe('image');
    expect($with['fields']['cap_bytes'])->toBe(IMAGE_CAP);
    // Permanent, never retryable: identical bytes against a fixed cap can only fail
    // identically, so the client fails the message rather than retrying.
    expect($with['retry_after'] ?? null)->toBeNull();

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('changes nothing for an animated image: the flag has no scale to suppress there', function () {
    ['token' => $token] = signIn();

    $gif = Fx::gifWithEveryMetadataShape();

    $flagged = Fx::post($token, Fx::meta('image', ['original' => true]), Fx::upload($gif, 'a.gif', 'image/gif'), Fx::thumb())
        ->assertCreated();
    $unflagged = Fx::post($token, Fx::meta('image'), Fx::upload($gif, 'b.gif', 'image/gif'), Fx::thumb())
        ->assertCreated();

    expect($flagged->json('attachment.width'))->toBe($unflagged->json('attachment.width'))
        ->and($flagged->json('attachment.animated'))->toBeTrue()
        ->and($unflagged->json('attachment.animated'))->toBeTrue();

    $rows = Attachment::query()->orderBy('id')->get();
    $flaggedBytes = Fx::disk()->get($rows[0]->storage_key);
    $unflaggedBytes = Fx::disk()->get($rows[1]->storage_key);

    // Byte-identical on both paths -- there is no resolution for the flag to have preserved
    // differently -- and the metadata this fixture carries (a comment, an XMP-like and an
    // ICC-like application extension, bytes after the trailer) is gone from BOTH, `original:
    // true` included: the container rule strips it unconditionally, the same as the re-encode
    // does for a still image.
    expect($flaggedBytes)->toBe($unflaggedBytes)
        ->and($flaggedBytes)->toBe(Fx::gifWithEveryMetadataShapeStripped());

    // And the one bound this path CAN apply -- the 2048px refusal -- still holds exactly as
    // hard with the flag set, which `AnimatedAttachmentTest`'s flagged, oversized case
    // establishes.
});

it('still refuses a decompression bomb before anything decodes', function () {
    ['token' => $token] = signIn();

    // 63 megapixels DECLARED in the SOF0 marker and no pixel data at all: `getimagesize()`
    // reads the header, refuses, and GD is never asked. The flag does not move
    // `assertPixelBudget`, which is why an original-quality upload is exactly as safe as a
    // downscaled one and needs no new guard.
    Fx::post(
        $token,
        Fx::meta('image', ['original' => true]),
        Fx::upload(Fx::jpegClaiming(9000, 7000), 'bomb.jpg'),
        Fx::thumb(),
    )
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.file', ['too_many_pixels'])
        ->assertJsonPath('error.retry_after', null);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('applies the orientation to the pixels on the flagged path too', function () {
    ['token' => $token] = signIn();

    // Well inside 2048 on both edges, so the bound is not what is being tested -- `orient()`
    // is, on the path where the scale is skipped.
    $response = Fx::post(
        $token,
        Fx::meta('image', ['original' => true]),
        Fx::upload(Fx::jpegWithExif(400, 200, 6), 'portrait.jpg'),
        Fx::thumb(),
    )->assertCreated();

    expect([$response->json('attachment.width'), $response->json('attachment.height')])->toBe([200, 400]);

    $stored = Fx::disk()->get(Attachment::query()->firstOrFail()->storage_key);

    expect(array_slice(getimagesizefromstring($stored), 0, 2))->toBe([200, 400]);
    expect(Fx::exifOf($stored))->not->toHaveKey('Orientation');
});

it('accepts the flag on a video, a document and a voice note and changes nothing', function () {
    ['token' => $token] = signIn();

    $video = Fx::mp4Video();
    $document = Fx::pdf();
    $voice = Fx::oggOpus();

    Fx::post($token, Fx::meta('video', ['original' => true]), Fx::upload($video, 'c.mp4'), Fx::thumb())
        ->assertCreated();
    Fx::post($token, Fx::meta('document', ['original' => true]), Fx::upload($document, 'd.pdf'))
        ->assertCreated();
    Fx::post($token, Fx::meta('voice', ['original' => true]), Fx::upload($voice, 'n.ogg'))
        ->assertCreated();

    // All three are already pass-through, so there is no downscale for the flag to skip.
    // Accepted and ignored rather than refused: a client sending it on a document has made a
    // harmless mistake, and a 422 would be a wire break for nothing.
    foreach (['video' => $video, 'document' => $document, 'voice' => $voice] as $kind => $bytes) {
        $attachment = Attachment::query()->where('kind', $kind)->firstOrFail();

        expect(Fx::disk()->get($attachment->storage_key))->toBe($bytes, "$kind was rewritten");
        expect((int) $attachment->size)->toBe(strlen($bytes));
    }
});

it('leaves no path to the unprocessed bytes', function () {
    ['token' => $token] = signIn();

    $original = Fx::jpegWithExif(800, 600);
    expect(Fx::exifOf($original))->toHaveKey('GPSLatitude');

    // Every client-supplied lever at once: the flag set, the kind declared `document` -- which
    // is the declaration that would skip processing if a declaration could -- and a media type
    // contradicting the bytes.
    $response = Fx::post(
        $token,
        Fx::meta('document', ['original' => true, 'blurhash' => Fx::BLURHASH]),
        Fx::upload($original, 'notes.pdf', 'application/pdf'),
        Fx::thumb(),
    )->assertCreated();

    // Steps 4 and 5 derive the kind from the BYTES. The declaration can narrow an audio
    // original and nothing else.
    expect($response->json('attachment.kind'))->toBe('image');
    expect($response->json('attachment.mime'))->toBe('image/jpeg');

    $stored = Fx::disk()->get(Attachment::query()->firstOrFail()->storage_key);

    expect($stored)->not->toBe($original);
    assertStripped($stored, 'mis-declared original');
    expect(array_slice(getimagesizefromstring($stored), 0, 2))->toBe([800, 600]);
});

it('refuses a non-boolean flag rather than coercing it', function () {
    ['token' => $token] = signIn();

    // Strict for the same reason `width` is: the client holds a `@Serializable` descriptor for
    // this part, so a Boolean arrives as a JSON boolean and `"true"` is a defect worth
    // surfacing.
    Fx::post($token, Fx::meta('image', ['original' => 'true']), Fx::upload(Fx::jpeg(80, 60), 'p.jpg'), Fx::thumb())
        ->assertStatus(422)
        ->assertJsonPath('error.fields.original', ['invalid']);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});
