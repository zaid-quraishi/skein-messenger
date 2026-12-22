<?php

declare(strict_types=1);

use App\Events\ConnectionRevoked;
use App\Models\Device;
use Illuminate\Support\Facades\Event;
use Illuminate\Support\Facades\Route;

it('has the extensions the upload pipeline decodes with', function () {
    /*
     * gd decodes, orients and re-encodes an uploaded image -- the re-encode being how EXIF GPS
     * and camera serials are destroyed, not an optimisation. exif reads the Orientation tag,
     * and is also the assertion side of the metadata-stripping tests, which read a stored file
     * back rather than trusting a log line. fileinfo is the sniff that makes a client-declared
     * mime type irrelevant.
     *
     * Without gd, the first photograph anyone uploads is a FATAL ERROR rather than an
     * exception: no error envelope, no triage log line, a bare 500.
     */
    expect(extension_loaded('gd'))->toBeTrue()
        ->and(extension_loaded('exif'))->toBeTrue()
        ->and(extension_loaded('fileinfo'))->toBeTrue();

    // Core, not gd: getimagesize() reads dimensions from the header without decoding, which is
    // what lets the pixel guard refuse a decompression bomb before anything allocates width x
    // height x 4 bytes.
    expect(function_exists('getimagesize'))->toBeTrue()
        ->and(function_exists('exif_read_data'))->toBeTrue();
});

it('has a gd built with every format the pipeline stores', function () {
    /*
     * `extension_loaded('gd')` is NOT enough, and this is the assertion that catches the
     * likeliest way this breaks. gd compiles happily with no JPEG, WebP or FreeType support at
     * all -- the extension loads, `php -m` prints `gd`, and every JPEG upload fails at decode.
     * That support comes from the `docker-php-ext-configure gd --with-jpeg --with-freetype
     * --with-webp` line in server/Dockerfile, which is one easily-dropped line, and nothing
     * else in the codebase reads it.
     *
     * The format list is exactly the one the processor preserves: a JPEG stays a JPEG, a PNG
     * stays a PNG, a WebP stays a WebP.
     */
    $gd = gd_info();

    expect($gd['JPEG Support'] ?? false)->toBeTrue()
        ->and($gd['PNG Support'] ?? false)->toBeTrue()
        ->and($gd['WebP Support'] ?? false)->toBeTrue()
        ->and($gd['FreeType Support'] ?? false)->toBeTrue();
});

it('can read back a memory limit to check a decode against', function () {
    /*
     * The pixel guard compares an image's decoded footprint against the limit, so the limit
     * has to be a number it can read. `ini_get` returning false or an empty string would make
     * that comparison silently compare against 0 and refuse everything -- or, worse, be
     * written as `>= 0` and refuse nothing.
     *
     * -1 (unlimited) is legitimate and is what a CLI test process usually reports; the
     * container pins 128M in ops/php/skein.ini. What must never hold is a value that casts to
     * 0.
     */
    $raw = ini_get('memory_limit');

    expect($raw)->toBeString()->not->toBe('');

    $limit = (int) $raw;

    expect($limit === -1 || $limit > 0)->toBeTrue();
});

/*
 * Blocker 4 -- 410 must not count toward the client-error threshold
 *
 * ThrottleClientErrors revokes a device after 60 4xx responses in 60 seconds, which is the
 * receive-only socket's stand-in for a per-connection invalid-frame threshold. `410
 * attachment_evicted` is a 4xx a CORRECT client receives over and over: the media budget is a
 * hard ceiling, so scrolling far enough back in an active conversation walks past originals
 * that have all aged out.
 */

it('does not count a 410 toward the client-error threshold', function () {
    ['token' => $ravi, 'device_id' => $deviceId] = signIn();

    Route::middleware(['api', 'auth:sanctum', 'device.active', 'client.errors'])
        ->get('/api/v1/__test/evicted', fn () => response()->json([], 410));

    // 70, comfortably past the 60-in-60s threshold, and all inside one window --
    // `RefreshDatabase` and the array cache store mean no wall-clock time passes here, so none
    // of these can roll out of the window and flatter the result.
    for ($i = 0; $i < 70; $i++) {
        test()->withToken($ravi)->getJson('/api/v1/__test/evicted')->assertStatus(410);
    }

    // The device survived: not revoked, and still able to make a request. The second half
    // matters on its own -- a revoked device answers 401 from EnsureDeviceActive, so a green
    // socket check with a dead credential would still be a broken session.
    expect(Device::query()->findOrFail($deviceId)->revoked_at)->toBeNull();

    test()->withToken($ravi)->getJson('/api/v1/devices')->assertOk();
});

it('still revokes a device on sixty 4xx that are not 410 or 429', function () {
    /*
     * The control. Without it, deleting the whole counter would pass the test above -- this is
     * what keeps the exclusion narrow rather than making the threshold decorative.
     */
    ['token' => $ravi, 'device_id' => $deviceId] = signIn();

    Route::middleware(['api', 'auth:sanctum', 'device.active', 'client.errors'])
        ->get('/api/v1/__test/missing', fn () => response()->json([], 404));

    for ($i = 0; $i < 60; $i++) {
        test()->withToken($ravi)->getJson('/api/v1/__test/missing')->assertStatus(404);
    }

    expect(Device::query()->findOrFail($deviceId)->revoked_at)->not->toBeNull();
});

it('revokes with reason client_errors, distinct from a deliberate revoke', function () {
    ['token' => $ravi, 'device_id' => $deviceId] = signIn();

    Route::middleware(['api', 'auth:sanctum', 'device.active', 'client.errors'])
        ->get('/api/v1/__test/missing2', fn () => response()->json([], 404));

    Event::fake([ConnectionRevoked::class]);

    for ($i = 0; $i < 60; $i++) {
        test()->withToken($ravi)->getJson('/api/v1/__test/missing2')->assertStatus(404);
    }

    Event::assertDispatched(
        ConnectionRevoked::class,
        fn (ConnectionRevoked $event) => $event->deviceId === $deviceId && $event->reason === 'client_errors',
    );
});
