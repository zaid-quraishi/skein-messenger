<?php

declare(strict_types=1);

use App\Actions\Users\UploadAvatar;
use App\Models\User;
use Illuminate\Http\UploadedFile;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Illuminate\Testing\TestResponse;
use Tests\Feature\Attachments\MediaFixtures as Fx;

/* The user avatar: squared, bounded, stripped, and replaced */

beforeEach(function (): void {
    Storage::fake('local');
    config(['skein.media.accel' => false]);
});

/** `POST /me/avatar` -- multipart, one `file` part, exactly as the client sends it. */
function postAvatar(string $token, ?UploadedFile $file): TestResponse
{
    return Fx::request()->withToken($token)->post('/api/v1/me/avatar', $file === null ? [] : ['file' => $file]);
}

/** The `{ab}/{uuid}` key inside a stored reference. */
function avatarKey(string $url): string
{
    $prefix = 'http://localhost/api/v1/avatars/';

    expect($url)->toStartWith($prefix);

    return substr($url, strlen($prefix));
}

/** The bytes behind whatever `users.avatar_url` currently names. */
function avatarBytes(int $userId): string
{
    return (string) Fx::disk()->get(UploadAvatar::PATH.avatarKey((string) User::query()->findOrFail($userId)->avatar_url));
}

/**
 * Every avatar file on disk -- the counterpart of `Fx::storedFiles()` for `att/`, and the
 * thing that makes "released its bytes" an assertion rather than a hope.
 *
 * @return list<string>
 */
function avatarFiles(): array
{
    return Fx::disk()->allFiles('avatars');
}

/**
 * The APP1/Exif segment `MediaFixtures` builds, so a fixture with its OWN pixels can carry
 * one.
 */
function withOrientation(string $jpeg, int $orientation): string
{
    $reference = Fx::jpegWithExif(8, 8, $orientation);
    $app1 = substr($reference, 2, strlen($reference) - strlen(Fx::jpeg(8, 8)));

    return substr($jpeg, 0, 2).$app1.substr($jpeg, 2);
}

it('stores a GPS-bearing photograph square, at the configured edge, stripped, and not as received', function () {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');

    $original = Fx::jpegWithExif(4000, 3000);

    $before = Fx::exifOf($original);
    expect($before)->toHaveKeys(['GPSLatitude', 'GPSLongitude', 'Make', 'Model', 'DateTimeOriginal'])
        ->and($before['UndefinedTag:0xA431'])->toBe('SN-4471-EXIF');

    $url = (string) postAvatar($token, Fx::upload($original, 'holiday.jpg'))
        ->assertOk()
        ->json('user.avatar_url');

    // The reference on the user record IS the one the response returned, and it is absolute --
    // which is what lets `SetGroupAvatar::validate()` take the identical value for a group.
    expect(User::query()->findOrFail($user->id)->avatar_url)->toBe($url)
        ->and($url)->toStartWith('http://localhost/api/v1/avatars/');

    $stored = avatarBytes((int) $user->id);
    $edge = (int) config('skein.avatar.edge');

    // Square, at exactly the edge: one aspect ratio and one size class for every avatar in the
    // system, so every renderer may assume both.
    expect(array_slice(getimagesizefromstring($stored), 0, 2))->toBe([$edge, $edge])
        // Decoded and re-encoded from its pixels, never stored as received.
        ->and($stored)->not->toBe($original);

    $exif = Fx::exifOf($stored);

    foreach (['GPSLatitude', 'GPSLongitude', 'Make', 'Model', 'DateTimeOriginal', 'UndefinedTag:0xA431'] as $tag) {
        expect($exif)->not->toHaveKey($tag, "the stored avatar leaked {$tag}");
    }

    // No EXIF and no GPS section at all, not merely no readable tags.
    expect($exif['SectionsFound'] ?? '')->not->toContain('EXIF')
        ->and($exif['SectionsFound'] ?? '')->not->toContain('GPS');
});

it('applies the orientation to the pixels, so the square is cut from the rotated image', function () {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');

    /*
     * Landscape pixels 400x200 plus Orientation 6 -- "rotate 90 degrees clockwise to see the
     * photograph as it was taken", which is what every portrait phone photograph looks like on
     * disk. A blue block sits at columns 100-140, rows 0-40 of the LANDSCAPE pixels; everything
     * else is red.
     *
     * Rotated, that block lands at the right edge of a 200x400 frame, a fifth of the way down
     * -- and after the centred square crop and the scale to 512, at roughly (410-510, 0-100) of
     * the stored image.
     */
    $canvas = imagecreatetruecolor(400, 200);
    imagefilledrectangle($canvas, 0, 0, 399, 199, imagecolorallocate($canvas, 220, 30, 30));
    imagefilledrectangle($canvas, 100, 0, 140, 40, imagecolorallocate($canvas, 30, 30, 220));

    ob_start();
    imagejpeg($canvas, null, 100);
    $pixels = (string) ob_get_clean();

    postAvatar($token, Fx::upload(withOrientation($pixels, 6), 'portrait.jpg'))->assertOk();

    $stored = avatarBytes((int) $user->id);
    $edge = (int) config('skein.avatar.edge');

    expect(array_slice(getimagesizefromstring($stored), 0, 2))->toBe([$edge, $edge]);

    $decoded = imagecreatefromstring($stored);
    $blue = fn (int $x, int $y): bool => (imagecolorat($decoded, $x, $y) & 0xFF) > 120
        && ((imagecolorat($decoded, $x, $y) >> 16) & 0xFF) < 120;

    expect($blue(460, 50))->toBeTrue('the orientation was not applied to the pixels')
        ->and($blue(50, 50))->toBeFalse('the stored image is the unrotated one')
        // And the tag itself is gone, so no viewer rotates it a second time.
        ->and(Fx::exifOf($stored))->not->toHaveKey('Orientation');
});

it('UPSCALES a small avatar to the edge, which is deliberate and true only here', function () {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');

    postAvatar($token, Fx::upload(Fx::jpeg(200, 200), 'small.jpg'))->assertOk();

    // 200 in, `avatar.edge` out. `reencode()`'s `scaleDown()` never upscales; `square()` is
    // the one method in the product that may -- correct for an avatar, where one size class
    // buys every renderer an assumption, and wrong for message media, which is why the two
    // methods are separate.
    expect(array_slice(getimagesizefromstring(avatarBytes((int) $user->id)), 0, 2))
        ->toBe([(int) config('skein.avatar.edge'), (int) config('skein.avatar.edge')]);
});

it('refuses a file that is not a supported image and leaves the existing avatar untouched', function (string $bytes, string $name) {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');

    postAvatar($token, Fx::upload(Fx::jpeg(600, 600), 'first.jpg'))->assertOk();

    $kept = User::query()->findOrFail($user->id)->avatar_url;
    $files = avatarFiles();

    postAvatar($token, Fx::upload($bytes, $name))
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        // Permanent, not retryable: identical bytes cannot become a supported image later, so
        // the client fails the change rather than retrying it for ever.
        ->assertJsonPath('error.retry_after', null);

    expect(User::query()->findOrFail($user->id)->avatar_url)->toBe($kept)
        ->and(avatarFiles())->toBe($files);
})->with([
    'a PDF' => [fn () => Fx::pdf(), 'doc.pdf'],
    'an animated GIF' => [fn () => Fx::animatedGif(), 'loop.gif'],
    'an ELF binary' => [fn () => Fx::elf(), 'a.out'],
    'bytes libmagic cannot place' => [fn () => Fx::unidentifiable(), 'blob'],
    'a JPEG that does not decode' => [fn () => Fx::truncatedJpeg(), 'broken.jpg'],
]);

it('refuses a body over the byte cap and one declaring more pixels than the decode bound permits', function () {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');

    postAvatar($token, Fx::upload(Fx::jpeg(600, 600), 'first.jpg'))->assertOk();

    $kept = User::query()->findOrFail($user->id)->avatar_url;
    $files = avatarFiles();
    $cap = (int) config('skein.avatar.max_bytes');

    postAvatar($token, Fx::uploadOfSize(Fx::jpeg(400, 400), $cap + 1, 'huge.jpg'))
        ->assertStatus(422)
        ->assertJsonPath('error.fields.file', ['too_large']);

    /*
     * A header claiming 60 megapixels and carrying no pixel data at all. GD would need ~240 MB
     * to decode it and would die as a FATAL ERROR rather than an exception; `getimagesize()`
     * reads the SOF0 marker, costs nothing, and refuses before anything allocates -- which is
     * the whole reason the check sits where it does in the order.
     */
    postAvatar($token, Fx::upload(Fx::jpegClaiming(10_000, 6_000), 'bomb.jpg'))
        ->assertStatus(422)
        ->assertJsonPath('error.fields.file', ['too_many_pixels']);

    expect((int) config('skein.media.max_pixels'))->toBeLessThan(10_000 * 6_000)
        ->and(User::query()->findOrFail($user->id)->avatar_url)->toBe($kept)
        ->and(avatarFiles())->toBe($files);
});

it('refuses a missing part and an empty body without touching anything', function () {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');

    postAvatar($token, null)
        ->assertStatus(422)
        ->assertJsonPath('error.fields.file', ['required']);

    postAvatar($token, Fx::upload('', 'nothing.jpg'))
        ->assertStatus(422)
        ->assertJsonPath('error.fields.file', ['empty']);

    expect(User::query()->findOrFail($user->id)->avatar_url)->toBeNull()
        ->and(avatarFiles())->toBe([]);
});

it('replaces the previous avatar and releases its bytes', function () {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');

    $first = (string) postAvatar($token, Fx::upload(Fx::jpeg(800, 600), 'one.jpg'))->assertOk()->json('user.avatar_url');
    $firstKey = UploadAvatar::PATH.avatarKey($first);

    expect(Fx::disk()->exists($firstKey))->toBeTrue();

    $second = (string) postAvatar($token, Fx::upload(Fx::png(700, 900), 'two.png'))->assertOk()->json('user.avatar_url');

    expect($second)->not->toBe($first)
        ->and(User::query()->findOrFail($user->id)->avatar_url)->toBe($second)
        ->and(Fx::disk()->exists($firstKey))->toBeFalse()
        ->and(avatarFiles())->toHaveCount(1)
        // The format family survived the round trip: a PNG avatar is a PNG.
        ->and(getimagesizefromstring(avatarBytes((int) $user->id))['mime'])->toBe('image/png');

    Fx::request()->withToken($token)->get(parse_url($first, PHP_URL_PATH))->assertNotFound();
});

it('clears the avatar to NULL and removes the file', function () {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');

    postAvatar($token, Fx::upload(Fx::jpeg(600, 600), 'one.jpg'))->assertOk();

    Fx::request()->withToken($token)->delete('/api/v1/me/avatar')
        ->assertOk()
        ->assertJsonPath('user.avatar_url', null);

    expect(User::query()->findOrFail($user->id)->avatar_url)->toBeNull()
        // Not a stored default image: `avatar_url IS NULL` is the whole representation of "no
        // avatar", which is what makes the client's monogram the only placeholder in the
        // product.
        ->and(avatarFiles())->toBe([]);

    // Clearing a cleared avatar is a no-op, not a 404.
    Fx::request()->withToken($token)->delete('/api/v1/me/avatar')
        ->assertOk()
        ->assertJsonPath('user.avatar_url', null);
});

it('reaches a peer through the delta that already carries the user record', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId] = pair();

    // The write uses the DATABASE clock, which Carbon's travel() cannot move, so the row is
    // rewound and the write is asserted to have pulled it forward.
    DB::update("UPDATE users SET updated_at = now() - interval '1 hour' WHERE id = :id", ['id' => $ashaId]);
    $before = User::query()->findOrFail($ashaId)->updated_at;

    $since = urlencode(now()->subMinute()->toIso8601String());

    $url = (string) postAvatar($asha, Fx::upload(Fx::jpeg(600, 600), 'one.jpg'))->assertOk()->json('user.avatar_url');

    // No new cursor, no new endpoint, no new socket frame and no fan-out job: the avatar is a
    // field of the user record, `updated_at` is the whole propagation mechanism, and the delta
    // that already delivers that record delivers it.
    expect(User::query()->findOrFail($ashaId)->updated_at->greaterThan($before))->toBeTrue();

    $delta = test()->withToken($ravi)->getJson("/api/v1/conversations?since={$since}")->assertOk()->json();
    $peer = collect($delta['users'])->firstWhere('id', $ashaId);

    expect($peer)->not->toBeNull()
        ->and($peer['avatar_url'])->toBe($url);
});

it('lets a user set only their own avatar', function () {
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    postAvatar($asha, Fx::upload(Fx::jpeg(600, 600), 'one.jpg'))->assertOk();

    // The subject is `me` and nothing else. There is no route on which another user's id could
    // be written, so the rule is structural rather than a check somebody could forget -- which
    // is what this last assertion pins.
    expect(User::query()->findOrFail($ashaUser->id)->avatar_url)->not->toBeNull()
        ->and(User::query()->findOrFail($raviUser->id)->avatar_url)->toBeNull()
        ->and(app('router')->getRoutes()->getByName('me.avatar.store')->uri())->toBe('api/v1/me/avatar')
        ->and(app('router')->getRoutes()->getByName('me.avatar.destroy')->uri())->toBe('api/v1/me/avatar');
});

it('sniffs, decodes and re-encodes an upload asserting by every available means that it need not be', function () {
    ['token' => $token, 'user' => $user] = signIn('asha@example.com', 'asha');

    $original = Fx::jpegWithExif(900, 700);

    postAvatar($token, Fx::upload($original, 'definitely-not-an-image.pdf', 'application/pdf'))->assertOk();

    $stored = avatarBytes((int) $user->id);
    $edge = (int) config('skein.avatar.edge');

    expect($stored)->not->toBe($original)
        ->and(array_slice(getimagesizefromstring($stored), 0, 2))->toBe([$edge, $edge])
        ->and(Fx::exifOf($stored))->not->toHaveKey('GPSLatitude')
        // The declared type decided nothing: the bytes are a JPEG and so is the stored file.
        ->and(getimagesizefromstring($stored)['mime'])->toBe('image/jpeg');
});

it('serves the bytes to an authenticated caller only, from an unguessable key', function () {
    ['token' => $token] = signIn('asha@example.com', 'asha');

    $url = (string) postAvatar($token, Fx::upload(Fx::jpeg(600, 600), 'one.jpg'))->assertOk()->json('user.avatar_url');
    $path = (string) parse_url($url, PHP_URL_PATH);
    $key = avatarKey($url);

    // Both halves of the claim, and neither alone. The route is authenticated...
    Fx::request()->withoutToken()->get($path)->assertUnauthorized();

    $response = Fx::request()->withToken($token)->get($path)
        ->assertOk()
        ->assertHeader('Content-Type', 'image/jpeg')
        ->assertHeader('X-Content-Type-Options', 'nosniff')
        ->assertHeader('Vary', 'Authorization');

    $cacheControl = $response->headers->get('Cache-Control');

    // `private` is not negotiable and `immutable` is free: a key's bytes are written once and
    // never rewritten, because a replacement is a new key.
    expect($cacheControl)->toContain('private')
        ->and($cacheControl)->toContain('immutable')
        ->and($cacheControl)->toContain('max-age=31536000');

    // ...and the key is a random UUID under a two-character shard of itself, so holding a user
    // id tells a caller nothing about where their avatar lives.
    expect($key)->toMatch('#^'.UploadAvatar::KEY_PATTERN.'$#')
        ->and(substr($key, 0, 2))->toBe(substr($key, 3, 2));
});

it('refuses a key outside the shard shape at the router, before any handler runs', function (string $key) {
    ['token' => $token] = signIn('asha@example.com', 'asha');

    Fx::request()->withToken($token)->get('/api/v1/avatars/'.$key)->assertNotFound();
})->with([
    'traversal' => ['../../../etc/passwd'],
    'an attachment key' => ['att/ab/1e1f0e4a-0b6a-4f7a-9c2f-2b4a3d5e6f70'],
    'uppercase hex' => ['AB/1E1F0E4A-0B6A-4F7A-9C2F-2B4A3D5E6F70'],
    'no shard' => ['1e1f0e4a-0b6a-4f7a-9c2f-2b4a3d5e6f70'],
]);

it('hands the bytes to nginx when accel is configured, after PHP has authorised the request', function () {
    ['token' => $token] = signIn('asha@example.com', 'asha');

    $url = (string) postAvatar($token, Fx::upload(Fx::jpeg(600, 600), 'one.jpg'))->assertOk()->json('user.avatar_url');
    $path = (string) parse_url($url, PHP_URL_PATH);

    config(['skein.media.accel' => true]);

    // The header is emitted only after the auth middleware has run, exactly as on the
    // attachment path: `internal;` stops a direct request for `/__media/...` but not a handler
    // that emitted the header too early.
    Fx::request()->withoutToken()->get($path)->assertUnauthorized()->assertHeaderMissing('X-Accel-Redirect');

    Fx::request()->withToken($token)->get($path)
        ->assertOk()
        ->assertHeader(
            'X-Accel-Redirect',
            ((string) config('skein.media.accel_path')).UploadAvatar::PATH.avatarKey($url),
        );
});
