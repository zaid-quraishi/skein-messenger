<?php

declare(strict_types=1);

use App\Support\PairingCode;
use Illuminate\Support\Facades\DB;

it('still refuses a web platform on the verification path, unchanged', function () {
    $code = issueCode('ravi@example.com');

    $this->postJson('/api/v1/auth/verify', [
        'email' => 'ravi@example.com',
        'code' => $code,
        'device' => ['name' => 'Chrome', 'platform' => 'web'],
    ])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonStructure(['error' => ['fields' => ['device.platform']]]);

    expect(DB::table('devices')->count())->toBe(0)
        ->and(DB::table('personal_access_tokens')->count())->toBe(0);
});

it('leaves the verification response shape exactly as it was', function () {
    $code = issueCode('ravi@example.com');

    $response = $this->postJson('/api/v1/auth/verify', [
        'email' => 'ravi@example.com',
        'code' => $code,
        'device' => ['name' => 'Pixel 8', 'platform' => 'android'],
    ])->assertOk();

    // The first verification of a new address: token, device, needs_profile, and no `user`.
    // Byte-for-byte the shape `VerifyAuthTest` already asserts.
    expect(array_keys($response->json()))->toBe(['token', 'device', 'needs_profile'])
        ->and(array_keys($response->json('device')))
        ->toBe(['id', 'name', 'platform', 'last_seen_at', 'created_at', 'current'])
        ->and($response->json('device.platform'))->toBe('android')
        ->and($response->json('needs_profile'))->toBeTrue();
});

it('emits no socket frame from any pairing route', function () {
    ['token' => $phone] = signIn();

    $recorder = recordBroadcasts();

    $session = pairingOpen()->assertOk()->json();
    pairingCollect($session['secret'])->assertOk();
    pairingConfirm($phone, $session['code'])->assertNoContent();
    pairingCollect($session['secret'])->assertOk();

    // A refused confirmation and a refused collection likewise.
    pairingConfirm($phone, PairingCode::generate())->assertStatus(404);
    pairingCollect(PairingCode::generateSecret())->assertStatus(404);

    expect($recorder->sent)->toBe([]);
});

it('keeps the messaging frame set at twelve, and adds no broadcast class', function () {
    $frames = [
        'conn.close', 'conv.changed', 'delivered.update', 'msg.delete', 'msg.edit', 'msg.new',
        'pin.update', 'poll.update', 'read.update', 'reaction.update', 'ticks.update', 'typing',
    ];

    expect($frames)->toHaveCount(12);

    $classes = array_map(fn (string $f) => basename($f, '.php'), glob(app_path('Events/*.php')));

    sort($classes);

    // `MessageCreated`, `ReactionChanged`, `PollChanged` and `PinChanged` are internal
    // after-commit events that trigger the four fan-out jobs; the others each carry one frame.
    expect($classes)->toBe([
        'CallSignal', 'ConnectionRevoked', 'ConversationChanged', 'DeliveredUpdated', 'MessageCreated', 'MessageDeleted',
        'MessageEdited', 'PinChanged', 'PollChanged', 'ReactionChanged', 'ReadUpdated',
        'TicksUpdated', 'TypingChanged',
    ]);

    $eventFrames = [
        'ConnectionRevoked' => 'conn.close',
        'ConversationChanged' => 'conv.changed',
        'DeliveredUpdated' => 'delivered.update',
        'MessageDeleted' => 'msg.delete',
        'MessageEdited' => 'msg.edit',
        'ReadUpdated' => 'read.update',
        'TicksUpdated' => 'ticks.update',
        'TypingChanged' => 'typing',
    ];
    foreach ($eventFrames as $class => $frame) {
        expect((string) file_get_contents(app_path("Events/{$class}.php")))->toContain("'{$frame}'")
            ->and($frames)->toContain($frame);
    }

    // The names the jobs publish by hand rather than through an event class.
    $jobs = [
        'FanOutMessage' => 'msg.new',
        'FanOutReaction' => 'reaction.update',
        'FanOutPoll' => 'poll.update',
        'FanOutPin' => 'pin.update',
    ];
    foreach ($jobs as $job => $frame) {
        expect((string) file_get_contents(app_path("Jobs/{$job}.php")))->toContain("'{$frame}'")
            ->and($frames)->toContain($frame);
    }
});

it('still answers the uniform JSON envelope for an unknown api path', function () {
    $this->getJson('/api/v1/typo')
        ->assertStatus(404)
        ->assertHeader('content-type', 'application/json')
        ->assertExactJson(['error' => ['code' => 'not_found', 'message' => 'Not found.']]);

    // Without an Accept header too -- a bare curl is how the SPA fallback would most plausibly
    // be reached by mistake, and the render closure keys on the PATH as well as on the header
    // for exactly this case.
    $bare = $this->get('/api/v1/nope');

    $bare->assertStatus(404);

    expect($bare->getContent())->not->toContain('<html')
        ->and(json_decode($bare->getContent(), true))
        ->toBe(['error' => ['code' => 'not_found', 'message' => 'Not found.']]);
});

it('answers nothing outside the client mount with the client', function () {
    // An unmatched path under a server prefix re-raises not-found rather than answering with a
    // page, and so does anything outside the mount.
    foreach (['/api/v1/nope', '/storage/nope', '/webhooks/nope', '/nonsense'] as $path) {
        expect($this->get($path)->getStatusCode())
            ->toBeGreaterThanOrEqual(400, "{$path} was answered rather than refused");
    }

    // And the one that carries the actual hazard is a 404 exactly.
    $this->get('/api/v1/nope')->assertStatus(404);
    $this->get('/webhooks/nope')->assertStatus(404);
    $this->get('/nonsense')->assertStatus(404);
});

it('sends the bare host to the client mount', function () {
    $this->get('/')->assertRedirect('/app/');
});

it('serves the client document for a path the client-side router owns', function () {
    // `/app/c/42` matches no file, is under the mount, and is exactly what a deep link into a
    // conversation looks like. The bundle is gitignored, so a checkout that has not run the
    // front-end build skips rather than fails -- the assertion is about ROUTING, and there is
    // nothing to route to.
    if (! is_file(public_path('app/index.html'))) {
        test()->markTestSkipped('front-end bundle not built in this checkout');
    }

    $this->get('/app/c/42')->assertOk();
    $this->get('/app')->assertOk();
});
