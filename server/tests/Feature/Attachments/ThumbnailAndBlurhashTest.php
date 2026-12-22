<?php

declare(strict_types=1);

use App\Models\Attachment;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Tests\Feature\Attachments\MediaFixtures as Fx;

/*
 * Thumbnails and BlurHashes
 *
 * Both are client-generated and neither is optional for a visual kind. The thumbnail comes from
 * the device because only the device can produce one for a VIDEO without a server-side decoder,
 * and the deployment target has none; requiring it for images too keeps the two visual kinds on
 * one path.
 */

beforeEach(function (): void {
    Storage::fake('local');
});

it('refuses an image and a video that carry no thumbnail, retaining nothing', function () {
    ['token' => $token] = signIn();

    Fx::post($token, Fx::meta('image'), Fx::upload(Fx::jpeg(200, 150), 'p.jpg'))
        ->assertStatus(422)
        ->assertJsonPath('error.fields.thumb', ['required']);

    Fx::post($token, Fx::meta('video'), Fx::upload(Fx::mp4Video(), 'c.mp4'))
        ->assertStatus(422)
        ->assertJsonPath('error.fields.thumb', ['required']);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('accepts a thumbnail of exactly 64 KB and refuses one byte more', function () {
    ['token' => $token] = signIn();

    $bound = (int) config('skein.media.thumb_max_bytes');

    Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::jpeg(200, 150), 'p.jpg'),
        Fx::uploadOfSize(Fx::jpeg(480, 360), $bound + 1, 'thumb.jpg'),
    )
        ->assertStatus(422)
        ->assertJsonPath('error.fields.thumb', ['too_large']);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);

    Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::jpeg(200, 150), 'p.jpg'),
        Fx::uploadOfSize(Fx::jpeg(480, 360), $bound, 'thumb.jpg'),
    )->assertCreated();

    expect(Attachment::count())->toBe(1);
});

it('refuses a thumbnail that does not decode, retaining neither it nor the original', function () {
    ['token' => $token] = signIn();

    Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::jpeg(200, 150), 'p.jpg'),
        Fx::upload(Fx::truncatedJpeg(), 'thumb.jpg', 'image/jpeg'),
    )
        ->assertStatus(422)
        ->assertJsonPath('error.fields.thumb', ['undecodable']);

    // Partial success is not success: the original transferred fine and is still not retained,
    // because the row it would have belonged to does not exist.
    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('refuses a thumbnail that is not a JPEG or a WebP', function () {
    ['token' => $token] = signIn();

    // A PNG decodes perfectly well and is still refused: the two families are the contract,
    // and a client sending a third has a bug worth surfacing.
    Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::jpeg(200, 150), 'p.jpg'),
        Fx::upload(Fx::png(320, 240), 'thumb.png', 'image/png'),
    )
        ->assertStatus(422)
        ->assertJsonPath('error.fields.thumb', ['unsupported']);

    // And one that is far too large to be a thumbnail, whatever it weighs.
    Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::jpeg(200, 150), 'p.jpg'),
        Fx::upload(Fx::jpeg(1000, 800), 'thumb.jpg', 'image/jpeg'),
    )
        ->assertStatus(422)
        ->assertJsonPath('error.fields.thumb', ['too_large']);

    expect(Fx::storedFiles())->toBe([]);
});

it('stores a thumbnail cropped from a photograph without its location', function () {
    ['token' => $token] = signIn();

    $thumb = Fx::jpegWithExif(400, 300);
    expect(Fx::exifOf($thumb))->toHaveKey('GPSLatitude');

    $response = Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::jpeg(200, 150), 'p.jpg'),
        Fx::upload($thumb, 'thumb.jpg', 'image/jpeg'),
    )->assertCreated();

    $stored = Fx::disk()->get(Attachment::query()->findOrFail($response->json('attachment.id'))->thumb_key);

    // A thumbnail cropped from a photograph carries the same GPS tag the photograph did, so it
    // is stripped by the same rule.
    expect(Fx::exifOf($stored))->not->toHaveKey('GPSLatitude');
    expect(Fx::exifOf($stored)['SectionsFound'] ?? '')->not->toContain('GPS');
});

it('keeps the original and the thumbnail on distinct, independently removable keys', function () {
    ['token' => $token] = signIn();

    $response = Fx::post($token, Fx::meta('image'), Fx::upload(Fx::jpeg(200, 150), 'p.jpg'), Fx::thumb())
        ->assertCreated();

    $attachment = Attachment::query()->findOrFail($response->json('attachment.id'));

    expect($attachment->storage_key)->not->toBe($attachment->thumb_key);
    expect($attachment->thumb_key)->toBe($attachment->storage_key.'.t');
    expect(Fx::storedFiles())->toHaveCount(2);

    // Eviction removes the original and leaves the thumbnail: the two keys being separate is
    // the ENTIRE mechanism by which an evicted attachment keeps its picture.
    DB::table('attachments')->where('id', $attachment->id)
        ->update(['storage_key' => null, 'evicted_at' => now()]);
    Fx::disk()->delete($attachment->storage_key);

    expect(Fx::disk()->exists($attachment->thumb_key))->toBeTrue();
    expect(Fx::storedFiles())->toHaveCount(1);

    // And the reverse holds: removing the thumbnail leaves nothing else behind.
    Fx::disk()->delete($attachment->thumb_key);
    expect(Fx::storedFiles())->toBe([]);
});

it('refuses a document or a voice note that supplies a thumbnail or a BlurHash', function () {
    ['token' => $token] = signIn();

    // All four combinations, refused rather than stored and then ignored.
    Fx::post($token, Fx::meta('document'), Fx::upload(Fx::pdf(), 'd.pdf'), Fx::thumb())
        ->assertStatus(422)->assertJsonPath('error.fields.thumb', ['not_permitted']);

    Fx::post($token, Fx::meta('voice'), Fx::upload(Fx::oggOpus(), 'n.ogg'), Fx::thumb())
        ->assertStatus(422)->assertJsonPath('error.fields.thumb', ['not_permitted']);

    Fx::post($token, Fx::meta('document', ['blurhash' => Fx::BLURHASH]), Fx::upload(Fx::pdf(), 'd.pdf'))
        ->assertStatus(422)->assertJsonPath('error.fields.blurhash', ['not_permitted']);

    Fx::post($token, Fx::meta('voice', ['blurhash' => Fx::BLURHASH]), Fx::upload(Fx::oggOpus(), 'n.ogg'))
        ->assertStatus(422)->assertJsonPath('error.fields.blurhash', ['not_permitted']);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('refuses a visual upload carrying no BlurHash', function () {
    ['token' => $token] = signIn();

    Fx::post($token, Fx::meta('image', ['blurhash' => null]), Fx::upload(Fx::jpeg(200, 150), 'p.jpg'), Fx::thumb())
        ->assertStatus(422)
        ->assertJsonPath('error.fields.blurhash', ['required']);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('refuses an over-length or non-base83 BlurHash and stores neither truncated', function () {
    ['token' => $token] = signIn();

    $max = (int) config('skein.media.blurhash_max');

    $cases = [
        // 65 characters: one over the bound, and the column's width.
        str_repeat('a', $max + 1),
        // Base83 excludes the quote, the backslash, the ampersand and space.
        'LEHV6nWB2yk8pyo0adR"',
        'LEHV6nWB2yk8 pyo0adR',
        'LEHV6nWB2yk8\\pyo0adR',
        // Too short to be any legal component count.
        'LEHV',
    ];

    foreach ($cases as $blurhash) {
        Fx::post(
            $token,
            Fx::meta('image', ['blurhash' => $blurhash]),
            Fx::upload(Fx::jpeg(200, 150), 'p.jpg'),
            Fx::thumb(),
        )
            ->assertStatus(422)
            ->assertJsonPath('error.fields.blurhash', ['invalid']);
    }

    // Nothing was stored truncated, because nothing was stored at all.
    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);

    // Exactly at the bound is accepted.
    Fx::post(
        $token,
        Fx::meta('image', ['blurhash' => str_repeat('a', $max)]),
        Fx::upload(Fx::jpeg(200, 150), 'p.jpg'),
        Fx::thumb(),
    )->assertCreated();

    expect(Attachment::query()->firstOrFail()->blurhash)->toBe(str_repeat('a', $max));
});

it('records a null BlurHash for a document', function () {
    ['token' => $token] = signIn();

    $response = Fx::post($token, Fx::meta('document'), Fx::upload(Fx::pdf(), 'd.pdf'))->assertCreated();

    expect($response->json('attachment.blurhash'))->toBeNull();
    expect(Attachment::query()->firstOrFail()->blurhash)->toBeNull();
});
