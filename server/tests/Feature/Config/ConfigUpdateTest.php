<?php

declare(strict_types=1);

use App\Support\BuildNumber;

/*
 * GET /config: what an Android client is told about its own updates
 *
 * The app ships through two channels — the Play Store and a direct-download APK — and only one
 * of them can update itself. This block is how the other one learns there is something newer,
 * and it is also the only thing in the product that can refuse to run a build that is already
 * on somebody's phone.
 */

it('publishes the android update block, wired to config and not frozen', function () {
    $update = test()->getJson('/api/v1/config')->assertOk()->json('update');

    expect($update['android']['min_build'])->toBe(config('skein.update.android.min_build'));
    expect($update['android']['latest_build'])->toBe(config('skein.update.android.latest_build'));
    expect($update['android']['download_url'])->toBe(config('skein.update.android.download_url'));

    // The rest of the payload is unchanged; this is an addition, not a replacement.
    $body = test()->getJson('/api/v1/config')->json();
    expect($body)->toHaveKeys(['protocol_version', 'web_url', 'ws', 'limits', 'update']);
});

it('sends the builds as numbers or null, never as strings', function () {
    $android = test()->getJson('/api/v1/config')->assertOk()->json('update.android');

    foreach (['min_build', 'latest_build'] as $key) {
        expect($android[$key] === null || is_int($android[$key]))
            ->toBeTrue("update.android.{$key} must be an int or null, got ".get_debug_type($android[$key]));
    }
});

/* BuildNumber: the cast that had to not happen */

it('reads a whole positive number and nothing else as a build', function () {
    expect(BuildNumber::parse('14'))->toBe(14);
    expect(BuildNumber::parse(' 14 '))->toBe(14, 'an operator pasting a value brings whitespace');
    expect(BuildNumber::parse('1'))->toBe(1);
    expect(BuildNumber::parse((string) BuildNumber::MAX))->toBe(BuildNumber::MAX);
});

it('refuses everything a plain int cast would silently turn into zero', function () {
    foreach (['latest', 'v14', '14.2', '1e3', '+14', 'null', '', '   '] as $junk) {
        expect(BuildNumber::parse($junk))->toBeNull("'{$junk}' must not become a floor");
    }

    expect(BuildNumber::parse(null))->toBeNull('unset states no floor');
});

it('refuses numbers that cannot name a real artefact', function () {
    expect(BuildNumber::parse('0'))->toBeNull('zero is a floor everything clears, so it is a typo');
    expect(BuildNumber::parse('-5'))->toBeNull();
    expect(BuildNumber::parse((string) (BuildNumber::MAX + 1)))
        ->toBeNull('Play refuses a versionCode above this, so no install could carry it');
});
