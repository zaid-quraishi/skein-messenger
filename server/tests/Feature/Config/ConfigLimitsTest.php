<?php

declare(strict_types=1);

/*
 * GET /config: the limits block, and the media caps on it
 *
 * This endpoint exists so a value can move without a Play Store release. The media caps are on
 * it for exactly that reason: a cap compiled into the client is one that cannot be relaxed
 * during an incident, and it is also what lets the device pre-check a 9 MB original before
 * staging it rather than pushing twenty megabytes off a phone to be told 413.
 */

it('publishes the media caps beside the other limits', function () {
    $limits = test()->getJson('/api/v1/config')->assertOk()->json('limits');

    expect($limits['image_max_bytes'])->toBe(config('skein.media.caps.image'));
    expect($limits['image_max_edge'])->toBe(config('skein.media.image_max_edge'));
    expect($limits['thumb_max_edge'])->toBe(config('skein.media.thumb_max_edge'));

    // Integers on the wire, not strings: the client models them as numbers and compares a file
    // length against them without parsing.
    foreach (['image_max_bytes', 'image_max_edge', 'thumb_max_edge'] as $key) {
        expect($limits[$key])->toBeInt();
    }

    // The caps are additions, not a replacement. The keys that were already here are still
    // here and still carry their configured values.
    expect($limits['body_max_codepoints'])->toBe(config('skein.body_max_codepoints'));
    expect($limits['sync_limit_max'])->toBe(config('skein.sync.limit_max'));
    expect($limits['sync_max_cursors'])->toBe(config('skein.sync.max_cursors'));
    expect($limits['heartbeat_interval'])->toBe(config('skein.presence.heartbeat_interval'));
});

/*
 * GET /config: the web origin invite links are built from
 *
 * `web_url` is on this response for the same reason the socket host is: it can move without a
 * Play Store release. Both clients concatenate it as `{web_url}/app/join/{code}`, so the
 * trailing slash is trimmed at the door -- a client that appended the path to `https://host/`
 * would hand out `https://host//app/join/x`, which the browser's boot parser (a single exact
 * match on `/app/join/<code>`) would not recognise as its own link.
 */

it('publishes the web origin, without a trailing slash, for the invite link both clients build', function () {
    $body = test()->getJson('/api/v1/config')->assertOk()->json();

    expect($body)->toHaveKey('web_url');
    expect($body['web_url'])->toBeString()->not->toBeEmpty();
    expect($body['web_url'])->not->toEndWith('/');

    // Wired to APP_URL -- the same value the server signs links with -- so a deployment cannot
    // get the signed links right and the invite links wrong.
    expect($body['web_url'])->toBe(rtrim((string) config('app.url'), '/'));
});

it('trims the trailing slash rather than trusting APP_URL to be written without one', function () {
    // The assertion above passes on any correctly-written APP_URL; this one is what proves the
    // rtrim exists, by handing it the shape that needs it.
    config(['app.url' => 'https://skein.example/']);

    test()->getJson('/api/v1/config')
        ->assertOk()
        ->assertJsonPath('web_url', 'https://skein.example');
});

it('serves the caps without authentication, because the client needs them before it has a token', function () {
    test()->getJson('/api/v1/config')
        ->assertOk()
        ->assertJsonPath('limits.image_max_edge', config('skein.media.image_max_edge'));
});
