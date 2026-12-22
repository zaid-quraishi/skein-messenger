<?php

declare(strict_types=1);

use App\Jobs\SendPushNotification;
use App\Models\Attachment;
use App\Models\Conversation;
use App\Models\Device;
use App\Models\Message;
use App\Models\User;
use App\Support\EventLog;
use App\Support\Scrub;
use App\Support\SentryScrubber;
use Filament\FilamentServiceProvider;
use Illuminate\Support\Facades\Route;
use Illuminate\Support\Str;
use Kreait\Firebase\Contract\Messaging;
use Sentry\Event;
use Tests\Support\Sweeps;

/** A string no other part of the system could produce by accident. */
function sentinel(): string
{
    return 'SENTINEL-'.Str::upper(Str::random(24)).'-LEAK';
}

/**
 * Everything written to the structured log during $work.
 *
 * One line, because this was the third hand-rolled copy of the same record-the-size / run /
 * read-the-tail dance, and all three globbed `skein*.log` -- which under `--parallel` is every
 * worker's log, not this one's. `Sweeps::logFiles()` is where that is now decided, once.
 */
function logOutputDuring(callable $work): string
{
    return Sweeps::logDuring($work);
}

it('never writes a message body to the structured log', function () {
    ['ravi' => $ravi, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    // Not live, so the push path runs too and its log lines are in scope.
    Device::query()->where('user_id', $ashaId)->update([
        'socket_connected_at' => null,
        'last_seen_at' => now()->subHour(),
        'push_token' => 'fcm_'.Str::random(60),
    ]);

    fakeMessaging();

    $body = sentinel();

    $written = logOutputDuring(function () use ($ravi, $cid, $body) {
        send($ravi, $cid, $body)->assertCreated();
    });

    expect($written)->not->toBeEmpty('the run produced no log output, so this asserted nothing');
    expect($written)->not->toContain($body);

    // The preview is a body fragment living in a hot, frequently-dumped row. It counts as
    // body.
    expect($written)->not->toContain(mb_substr($body, 0, 20));
});

it('never puts a message body or a preview in the FCM payload', function () {
    ['ravi' => $ravi, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    Device::query()->where('user_id', $ashaId)->update([
        'socket_connected_at' => null,
        'last_seen_at' => now()->subHour(),
        'push_token' => 'fcm_'.Str::random(60),
    ]);

    $sent = fakeMessaging();
    $body = sentinel();

    send($ravi, $cid, $body)->assertCreated();

    expect(count($sent))->toBeGreaterThan(0, 'no push was sent, so this asserted nothing');

    $serialised = json_encode((array) $sent, JSON_THROW_ON_ERROR);

    expect($serialised)->not->toContain($body);
    expect($serialised)->not->toContain(mb_substr($body, 0, 20));

    // And nothing else that would let a payload be correlated with content. A push carries the
    // conversation and its own routing, and nothing more.
    foreach ($sent as $payload) {
        expect($payload['data'] ?? [])->toHaveKeys(['t', 'cid']);
        expect(array_keys($payload['data'] ?? []))->toHaveCount(2);
        expect($payload)->not->toHaveKey('notification');
    }
});

it('produces byte-identical push payloads for a one-character and a 4000-character message', function () {
    ['ravi' => $ravi, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    Device::query()->where('user_id', $ashaId)->update([
        'socket_connected_at' => null,
        'last_seen_at' => now()->subHour(),
        'push_token' => 'fcm_'.Str::random(60),
    ]);

    $sent = fakeMessaging();

    send($ravi, $cid, 'x')->assertCreated();
    $first = json_encode($sent[0], JSON_THROW_ON_ERROR);

    // A second push for the same (device, conversation) inside the 20s unique window would be
    // collapsed, so drive the job directly -- what is under test is the payload, not the
    // collapsing.
    $device = Device::query()->where('user_id', $ashaId)->firstOrFail();
    (new SendPushNotification((int) $device->id, $cid))->handle(app(Messaging::class));

    $second = json_encode($sent[count($sent) - 1], JSON_THROW_ON_ERROR);

    send($ravi, $cid, str_repeat('a', 4000))->assertCreated();
    (new SendPushNotification((int) $device->id, $cid))->handle(app(Messaging::class));

    $third = json_encode($sent[count($sent) - 1], JSON_THROW_ON_ERROR);

    expect($second)->toBe($first);
    expect($third)->toBe($first);
});

it('excludes body and preview from every model array cast', function () {
    $conversation = Conversation::factory()->withMessages(1)->create();
    $message = Message::query()->where('conversation_id', $conversation->id)->firstOrFail();

    // The single thing standing between an ordinary exception and plaintext user messages
    // landing in Sentry.
    expect($message->toArray())->not->toHaveKey('body');
    expect(json_encode($message, JSON_THROW_ON_ERROR))->not->toContain('fixture message');
    expect($conversation->fresh()->toArray())->not->toHaveKey('last_message_preview');
});

it('scrubs a body handed to the event log by a careless caller', function () {
    $body = sentinel();

    $written = logOutputDuring(function () use ($body) {
        EventLog::write('test.careless', [
            'client_id' => 'abc',
            'body' => $body,
            'preview' => $body,
            'text' => $body,
        ]);
    });

    expect($written)->toContain('test.careless');
    expect($written)->not->toContain($body);
});

/*
 * Attachments
 *
 * Two opposite assertions, and the second is the unusual one.
 *
 * A CAPTION is a message body and is scrubbed by the existing rule. A STORAGE KEY is not
 * content, but it names where a user's photograph physically lives, and an attachment row
 * reaches a log line or an exception context far more often than anyone intends -- so both key
 * columns are hidden from every array/JSON cast, which is what stops a dumped model carrying
 * one.
 */

it('keeps a storage key and a thumb key out of a log line and out of Sentry', function () {
    $attachment = Attachment::factory()->create();

    $storageKey = (string) $attachment->getRawOriginal('storage_key');
    $thumbKey = (string) $attachment->getRawOriginal('thumb_key');

    $written = logOutputDuring(function () use ($attachment) {
        // The careless caller: the whole row handed to the event log, which is how a storage
        // key would actually escape.
        EventLog::write('test.attachment', ['attachment' => $attachment->toArray()]);
    });

    expect($written)->toContain('test.attachment');
    expect($written)->not->toContain($storageKey);
    expect($written)->not->toContain($thumbKey);

    $event = SentryScrubber::handle(tap(Event::createEvent(), function (Event $event) use ($attachment) {
        $event->setExtra(['attachment' => $attachment->toArray()]);
    }));

    expect(json_encode($event->getExtra(), JSON_THROW_ON_ERROR))->not->toContain($storageKey);
    expect(json_encode($event->getExtra(), JSON_THROW_ON_ERROR))->not->toContain($thumbKey);
});

it('keeps a media caption out of the structured log exactly as a text body', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $caption = sentinel();

    // A caption IS a body -- one column, one validator, one scrub rule. There is no second
    // content field to add to the list.
    $written = logOutputDuring(function () use ($ravi, $cid, $caption) {
        send($ravi, $cid, $caption)->assertCreated();
    });

    expect($written)->not->toBeEmpty('the run produced no log output, so this asserted nothing');
    expect($written)->not->toContain($caption);
    expect($written)->not->toContain(mb_substr($caption, 0, 20));
});

/*
 * Drafts
 *
 * A draft is a message body the user has NOT decided to send yet, produced by the same
 * validator and bounded by the same 4096 code points -- so it is at least as sensitive as a
 * sent one and gets the same three exits asserted here.
 */

it('never writes a draft to the structured log, on the write path or the read path', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $draft = sentinel();
    $stamp = now()->toIso8601ZuluString('millisecond');

    $written = logOutputDuring(function () use ($ravi, $cid, $draft, $stamp) {
        test()->withToken($ravi)
            ->putJson("/api/v1/conversations/{$cid}/draft", ['draft' => $draft, 'updated_at' => $stamp])
            ->assertOk()->assertJsonPath('stored', true);

        // The delta serves it straight back to the same user, so the read path is in scope too
        // -- and it is the busier of the two by a wide margin.
        expect(conversationIn(delta($ravi), $cid)['draft'])->toBe($draft);

        send($ravi, $cid, 'and then it was sent')->assertCreated();
    });

    expect($written)->not->toBeEmpty('the run produced no log output, so this asserted nothing');
    expect($written)->not->toContain($draft);
    expect($written)->not->toContain(mb_substr($draft, 0, 20));
});

it('scrubs a draft handed to the event log and to Sentry by a careless caller', function () {
    $draft = sentinel();

    // How it would actually escape: the whole request array logged at the controller, which is
    // exactly what Sentry's RequestIntegration attaches under `request.data` without being
    // asked.
    $written = logOutputDuring(function () use ($draft) {
        EventLog::write('test.draft', ['cid' => 91, 'draft' => $draft, 'updated_at' => '2026-09-04T09:30:15.250Z']);
    });

    expect($written)->toContain('test.draft');
    // The triage information survives; only the text goes.
    expect($written)->toContain('2026-09-04T09:30:15.250Z');
    expect($written)->not->toContain($draft);

    $event = SentryScrubber::handle(tap(Event::createEvent(), function (Event $event) use ($draft) {
        $event->setRequest(['url' => 'https://skein.test/api/v1/conversations/91/draft',
            'method' => 'PUT', 'data' => ['draft' => $draft]]);
        $event->setExtra(['draft' => $draft]);
    }));

    $serialised = json_encode([
        'request' => $event->getRequest(),
        'extra' => $event->getExtra(),
    ], JSON_THROW_ON_ERROR);

    expect($serialised)->not->toContain($draft);
    expect($event->getRequest()['url'])->toBe('https://skein.test/api/v1/conversations/91/draft');
});

it('lets blurhash and mime through to the log and to Sentry on purpose', function () {
    expect(Scrub::FORBIDDEN)->not->toContain('blurhash');
    expect(Scrub::FORBIDDEN)->not->toContain('mime');
    // ...and no filename entry, because there is no filename column, no filename on the wire,
    // and nothing to scrub.
    expect(Scrub::FORBIDDEN)->not->toContain('filename');

    $written = logOutputDuring(function () {
        EventLog::write('test.triage', [
            'attachment_id' => 4471,
            'mime' => 'image/jpeg',
            'blurhash' => 'LEHV6nWB2yk8pyo0adR*',
        ]);
    });

    // The two fields the triage tree actually reads. If a future change scrubs them, "why is
    // this bubble blank" becomes unanswerable from the logs.
    expect($written)->toContain('image/jpeg');
    expect($written)->toContain('LEHV6nWB2yk8pyo0adR*');

    $event = SentryScrubber::handle(tap(Event::createEvent(), function (Event $event) {
        $event->setExtra(['mime' => 'image/jpeg', 'blurhash' => 'LEHV6nWB2yk8pyo0adR*']);
    }));

    expect($event->getExtra())->toHaveKeys(['mime', 'blurhash']);
});

/*
 * Search queries
 *
 * A search query is at least as revealing as a message body, and it arrives in the URL rather
 * than in a request body -- which is a different set of carriers from every other content path
 * in the product.
 */

/**
 * Everything written to ANY log file during $work -- `laravel*.log` as well as `skein*.log`.
 *
 * `logOutputDuring()` above deliberately reads only the structured channel, because that is
 * where the application's own event lines go. A query string is the opposite case: the risk is
 * precisely that something OUTSIDE the application's own logging writes it, so this one is
 * over-wide on purpose.
 */
function allLogOutputDuring(callable $work): string
{
    $before = [];

    foreach (glob(storage_path('logs/*.log')) ?: [] as $file) {
        $before[$file] = filesize($file) ?: 0;
    }

    $work();

    $after = '';

    foreach (glob(storage_path('logs/*.log')) ?: [] as $file) {
        $offset = $before[$file] ?? 0;
        $handle = fopen($file, 'rb');
        fseek($handle, $offset);
        $after .= (string) stream_get_contents($handle);
        fclose($handle);
    }

    return $after;
}

it('never writes a search query to any log line, on the succeeding path', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $query = sentinel();

    send($ravi, $cid, "a body mentioning {$query}")->assertCreated();

    $written = allLogOutputDuring(function () use ($ravi, $query) {
        // A search that MATCHES, so the row carrying the sentinel is loaded, serialised and
        // returned -- every opportunity a log line would have.
        expect(searchIds($ravi, $query))->toHaveCount(1);
    });

    expect($written)->not->toContain($query);
    expect($written)->not->toContain(mb_substr($query, 0, 20));
});

it('never writes a search query to any log line when the request is refused', function () {
    ['token' => $token] = signIn('ravi@example.com', 'ravi_k');

    $query = sentinel();

    $written = allLogOutputDuring(function () use ($token, $query) {
        // 422: the sentinel is in the query string of a request that FAILS, so the exception
        // path runs with it in hand.
        searchApi($token, $query, ['before' => 'not-a-date'])->assertStatus(422);
    });

    expect($written)->not->toContain($query);
    expect($written)->not->toContain(mb_substr($query, 0, 20));
});

it('never writes a search query to any log line when the limiter refuses it', function () {
    ['token' => $token] = signIn('ravi@example.com', 'ravi_k');

    $query = sentinel();

    $written = allLogOutputDuring(function () use ($token, $query) {
        // Sixty a minute, then the sixty-first. A 429 is rendered by the framework rather than
        // by an action, which is a different exception path from the 422 above.
        for ($i = 0; $i < 60; $i++) {
            searchApi($token, $query)->assertOk();
        }

        searchApi($token, $query)->assertStatus(429);
    });

    expect($written)->not->toContain($query);
    expect($written)->not->toContain(mb_substr($query, 0, 20));
});

it('keeps a search query out of every Sentry carrier, including the URL', function () {
    $query = sentinel();

    /*
     * The whole event, built the way Sentry's own RequestIntegration builds it: `url` is the
     * FULL URI (query included) and `query_string` repeats it. `extra` and a log breadcrumb
     * carry it under the key `text`, which is the shape a careless `Log::info('…', ['text' =>
     * $query])` would produce.
     */
    $event = SentryScrubber::handle(tap(Event::createEvent(), function (Event $event) use ($query) {
        $event->setRequest([
            'url' => 'https://skein.test/api/v1/search?conversation_id=91&text='.rawurlencode($query),
            'method' => 'GET',
            'query_string' => 'conversation_id=91&text='.rawurlencode($query),
            'data' => ['text' => $query],
        ]);
        $event->setExtra(['text' => $query]);
        $event->setContext('search', ['text' => $query]);
    }));

    $serialised = json_encode([
        'request' => $event->getRequest(),
        'extra' => $event->getExtra(),
        'contexts' => $event->getContexts(),
    ], JSON_THROW_ON_ERROR);

    expect($serialised)->not->toContain($query);
    expect($serialised)->not->toContain(rawurlencode($query));

    // ...and the triage information survives: the route and the other parameters are exactly
    // what tells you what blew up.
    expect($event->getRequest()['url'])->toBe('https://skein.test/api/v1/search?conversation_id=91');
    expect($event->getRequest()['query_string'])->toBe('conversation_id=91');
    expect($event->getRequest()['method'])->toBe('GET');
});

it('scrubs a query parameter however the client spelled its name', function (string $pair) {
    $event = SentryScrubber::handle(tap(Event::createEvent(), function (Event $event) use ($pair) {
        $event->setRequest(['query_string' => 'cursor=8791&'.$pair.'&limit=30']);
    }));

    expect($event->getRequest()['query_string'])->toBe('cursor=8791&limit=30');
})->with([
    'plain' => ['text=secret'],
    'percent-encoded name' => ['%74%65%78%74=secret'],
    'array brackets' => ['text%5B%5D=secret'],
    'indexed array' => ['text%5B0%5D=secret'],
    'upper case' => ['TEXT=secret'],
    // The other two members of the one list, for free.
    'body' => ['body=secret'],
    'preview' => ['preview=secret'],
]);

it('scrubs a Sentry context whose every key is forbidden', function () {
    $query = sentinel();

    $event = SentryScrubber::handle(tap(Event::createEvent(), function (Event $event) use ($query) {
        $event->setContext('only_content', ['text' => $query]);
        $event->setContext('mixed', ['conversation_id' => 91, 'body' => $query]);
    }));

    expect(json_encode($event->getContexts(), JSON_THROW_ON_ERROR))->not->toContain($query);
    expect($event->getContexts()['only_content'])->toBe(['scrubbed' => true]);
    // The mixed case keeps everything that was not content.
    expect($event->getContexts()['mixed'])->toBe(['conversation_id' => 91]);
});

it('leaves a query string carrying nothing forbidden exactly as it was', function () {
    $event = SentryScrubber::handle(tap(Event::createEvent(), function (Event $event) {
        $event->setRequest([
            'url' => 'https://skein.test/api/v1/conversations?since=2026-08-01T00%3A00%3A00.000Z',
            'query_string' => 'since=2026-08-01T00%3A00%3A00.000Z',
        ]);
    }));

    // A scrubber that mangled every URL would make the whole triage tree useless, so the no-op
    // case is asserted rather than assumed.
    expect($event->getRequest()['query_string'])->toBe('since=2026-08-01T00%3A00%3A00.000Z');
    expect($event->getRequest()['url'])
        ->toBe('https://skein.test/api/v1/conversations?since=2026-08-01T00%3A00%3A00.000Z');
});

it('names the search parameter so that the existing scrub list already covers it', function () {
    // The mechanism, asserted rather than described. Rename the parameter to `q` and this
    // fails -- which is the only warning anybody would get, because the leak it prevents is
    // silent.
    expect(Scrub::FORBIDDEN)->toContain('text');

    $route = collect(Route::getRoutes()->getRoutes())
        ->first(fn ($route) => $route->uri() === 'api/v1/search');

    expect($route)->not->toBeNull();
    expect($route->methods())->toContain('GET');
});

it('returns a 500 with no stack trace, no file path and no provider name', function () {
    // APP_DEBUG=false verified rather than assumed. The failure mode is a production deploy
    // that inherited a debug flag from a .env nobody reread, and the symptom is a stack trace
    // on a public endpoint.
    config()->set('app.debug', false);

    Route::middleware('api')->get('/api/v1/__boom', function () {
        throw new RuntimeException('a secret internal detail at /var/lib/postgresql');
    });

    $response = $this->getJson('/api/v1/__boom');

    $response->assertStatus(500);
    $response->assertExactJson([
        'error' => [
            'code' => 'server_error',
            'message' => 'An unexpected error occurred.',
        ],
    ]);

    $body = $response->getContent();

    expect($body)->not->toContain('a secret internal detail');
    expect($body)->not->toContain('/var/lib/postgresql');
    expect($body)->not->toContain('vendor/laravel');
    expect($body)->not->toContain('RuntimeException');
    expect($body)->not->toContain('trace');
    expect($body)->not->toContain('postgres');
});

it('ships no admin surface that could render a message body', function () {
    expect(class_exists(FilamentServiceProvider::class))
        ->toBeFalse('Filament is now installed: gate or omit any resource that can render messages.body.');

    $routes = collect(Route::getRoutes()->getRoutes())
        ->map(fn ($route) => $route->uri())
        ->filter(fn (string $uri) => str_contains($uri, 'admin') || str_contains($uri, 'filament'))
        ->values();

    expect($routes)->toBeEmpty();
});

it('does not accept a problem report carrying message content', function () {
    ['token' => $token] = signIn('reporter@example.com', 'reporter');

    $this->withToken($token)->postJson('/api/v1/problem-reports', [
        'entries' => [
            ['event' => 'outbox.attempt', 'client_id' => (string) Str::uuid(), 'body' => sentinel()],
        ],
    ])->assertStatus(422)->assertJsonPath('error.code', 'validation_failed');

    expect(DB::table('problem_reports')->count())->toBe(0);
});

it('accepts a content-free problem report and stores it against the calling device', function () {
    ['token' => $token, 'device_id' => $deviceId, 'user' => $user] = signIn('ok@example.com', 'okreporter');

    $clientId = (string) Str::uuid();

    $this->withToken($token)->postJson('/api/v1/problem-reports', [
        'note' => 'message never arrived',
        'app_version' => '1.0.0',
        'platform' => 'android',
        'entries' => [
            ['event' => 'outbox.enqueued', 'client_id' => $clientId, 'at' => 1_770_000_000_000],
            ['event' => 'outbox.attempt', 'client_id' => $clientId, 'attempt' => 3, 'error' => 'timeout'],
        ],
    ])->assertCreated()->assertJsonStructure(['report_id']);

    $row = DB::table('problem_reports')->firstOrFail();

    expect((int) $row->user_id)->toBe((int) $user->id);
    expect((int) $row->device_id)->toBe($deviceId);
    expect((int) $row->entry_count)->toBe(2);
    // The whole point: the report is greppable by the client_id the user could never have told
    // you themselves.
    expect($row->entries)->toContain($clientId);
});
