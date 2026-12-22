<?php

declare(strict_types=1);

use App\Actions\Auth\IssueAuthCode;
use App\Actions\Users\UploadAvatar;
use App\Models\User;
use App\Support\Normalise;
use Illuminate\Broadcasting\Broadcasters\Broadcaster;
use Illuminate\Broadcasting\BroadcastException;
use Illuminate\Database\Query\Expression;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\Broadcast;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;
use Kreait\Firebase\Contract\Messaging;
use Kreait\Firebase\Messaging\Message;
use Tests\TestCase;

/*
 * Test Case
 *
 * Feature tests run against Postgres, not sqlite: the schema is not portable and is not meant
 * to be. citext, GENERATED ALWAYS AS IDENTITY, partial and expression indexes and the ON
 * CONFLICT ... WHERE inference target that makes find-or-create race-free are the
 * specification, so a different engine would prove nothing about them.
 */

pest()->extend(TestCase::class)
    ->use(RefreshDatabase::class)
    ->in('Feature');

/**
 * Issues a code through the action rather than the endpoint, so a test that needs several
 * codes for one address is not fighting the 1/min limiter.
 */
function issueCode(string $email): string
{
    $issued = app(IssueAuthCode::class)->handle(Normalise::email($email));

    expect($issued)->not->toBeNull();

    return $issued['code'];
}

/**
 * Full signup: code, verification, and (unless $username is null) profile completion. Returns
 * the bearer token, the device id and the user.
 *
 * @return array{token: string, device_id: int, user: User}
 */
function signIn(string $email = 'ravi@example.com', ?string $username = 'ravi_k', string $deviceName = 'Pixel 8'): array
{
    $code = issueCode($email);

    $response = test()->postJson('/api/v1/auth/verify', [
        'email' => $email,
        'code' => $code,
        'device' => ['name' => $deviceName, 'platform' => 'android'],
    ]);

    $response->assertOk();

    $token = (string) $response->json('token');

    if ($username !== null) {
        test()->withToken($token)->postJson('/api/v1/auth/profile', [
            'username' => $username,
            'display_name' => 'Ravi Kulkarni',
        ])->assertOk();
    }

    return [
        'token' => $token,
        'device_id' => (int) $response->json('device.id'),
        'user' => User::query()->where('email', Normalise::email($email))->firstOrFail(),
    ];
}

/* device pairing */

/**
 * `POST /link` -- opens a pairing session, returning `{code, secret, expires_at}`.
 *
 * Declared here rather than in one of the ten files that pair, for the reason
 * `conversationIn()` is: a helper declared in a test file is visible only to files loaded into
 * the same process, which is every file in a serial run and an arbitrary subset under
 * --parallel. Every helper in this block is prefixed `pairing*` for the collision-avoidance
 * reason `searchApi()` states.
 */
function pairingOpen(?string $deviceName = 'Chrome on Windows'): TestResponse
{
    return test()->postJson('/api/v1/link', $deviceName === null ? [] : ['device_name' => $deviceName]);
}

/**
 * `POST /devices/link` -- the phone's confirmation, carrying THE CODE and the phone's own
 * bearer token. There is no variant of this helper that sends a secret, because there is no
 * field on the route that would take one.
 */
function pairingConfirm(string $phoneToken, string $code): TestResponse
{
    return test()->withToken($phoneToken)->postJson('/api/v1/devices/link', ['code' => $code]);
}

/** `GET /link` -- collection, authorised by the secret in `X-Pairing-Secret`. */
function pairingCollect(string $secret): TestResponse
{
    return test()->withHeader('X-Pairing-Secret', $secret)->getJson('/api/v1/link');
}

/**
 * A complete pairing in one line: a phone signs in, opens a session, confirms it, and the
 * establishing client collects a working credential.
 *
 * `signIn()`'s sibling rather than a parameter on it, because the two are different exchanges
 * rather than one with a flag. `signIn()` hardcodes `'platform' => 'android'` and must keep
 * doing so -- the verification path refuses `web` by rule, and this helper is the only way a
 * `web` device comes into existence.
 *
 * @return array{token: string, device_id: int, user_id: int, phone: string, code: string, secret: string}
 */
function signInWeb(?string $phoneToken = null, string $deviceName = 'Chrome on Windows'): array
{
    $phone = $phoneToken ?? signIn()['token'];

    $session = pairingOpen($deviceName)->assertOk()->json();

    pairingConfirm($phone, $session['code'])->assertNoContent();

    $collected = pairingCollect($session['secret'])->assertOk()->json();

    return [
        'token' => (string) $collected['token'],
        'device_id' => (int) $collected['device']['id'],
        'user_id' => (int) $collected['user']['id'],
        'phone' => $phone,
        'code' => (string) $session['code'],
        'secret' => (string) $session['secret'],
    ];
}

/* end device pairing */

/**
 * `POST /conversations/{id}/accept` -- the recipient answers a message request. Declared here
 * rather than in one of the files that need it, for the reason `conversationIn()` is: a helper
 * declared in a test file is visible only to files loaded into the same process, which is
 * every file in a serial run and an arbitrary subset under `--parallel`.
 */
function acceptConversation(string $token, int $cid): TestResponse
{
    return test()->withToken($token)->postJson("/api/v1/conversations/{$cid}/accept");
}

/**
 * Two signed-in users sharing one accepted DM -- the setup nearly every messaging test needs.
 *
 * @return array{ravi: string, asha: string, ravi_id: int, asha_id: int, cid: int}
 */
function pair(): array
{
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $ashaUser->id])
        ->json('conversation.id');

    acceptConversation($asha, $cid)->assertNoContent();

    return [
        'ravi' => $ravi,
        'asha' => $asha,
        'ravi_id' => (int) $raviUser->id,
        'asha_id' => (int) $ashaUser->id,
        'cid' => $cid,
    ];
}

/**
 * `pair()` for the call suites: two signed-in users, one accepted DM, returned positionally
 * because the call tests destructure it that way.
 *
 * @return array{0: string, 1: object, 2: string, 3: object, 4: int}
 */
function callPair(): array
{
    ['token' => $callerToken, 'user' => $caller] = signIn('caller@example.com', 'caller_c');
    ['token' => $calleeToken, 'user' => $callee] = signIn('callee@example.com', 'callee_c');

    $cid = (int) test()->withToken($callerToken)->postJson('/api/v1/conversations', [
        'type' => 'dm', 'peer_user_id' => $callee->id,
    ])->json('conversation.id');

    acceptConversation($calleeToken, $cid)->assertNoContent();

    return [$callerToken, $caller, $calleeToken, $callee, $cid];
}

/**
 * `pair()`'s opposite number: the same two users, the same DM, and NO acceptance -- ravi has
 * written to a stranger and asha has not answered.
 *
 * @return array{ravi: string, asha: string, ravi_id: int, asha_id: int, cid: int}
 */
function requestPair(): array
{
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $ashaUser->id])
        ->assertOk()
        ->json('conversation.id');

    return [
        'ravi' => $ravi,
        'asha' => $asha,
        'ravi_id' => (int) $raviUser->id,
        'asha_id' => (int) $ashaUser->id,
        'cid' => $cid,
    ];
}

/**
 * Every user has a Saved Messages conversation from the moment their profile completes, so a
 * delta response is never a single row and positional assertions would test the wrong
 * conversation.
 *
 * Defined here rather than in one of the two test files that use it: a helper declared in a
 * test file is only visible to files loaded into the same process, which is every file in a
 * serial run and an arbitrary subset under --parallel.
 *
 * @param  array<string, mixed>  $payload
 * @return array<string, mixed>|null
 */
function conversationIn(array $payload, int $id): ?array
{
    foreach ($payload['conversations'] as $conversation) {
        if ($conversation['id'] === $id) {
            return $conversation;
        }
    }

    return null;
}

/**
 * The metadata delta, as a client sees it. Declared here rather than in one of the test files
 * that use it, for the reason `conversationIn()` is.
 *
 * @param  array<string, mixed>  $query
 * @return array<string, mixed>
 */
function delta(string $token, array $query = []): array
{
    return test()->withToken($token)
        ->getJson('/api/v1/conversations'.($query === [] ? '' : '?'.http_build_query($query)))
        ->assertOk()
        ->json();
}

/**
 * `RefreshDatabase` wraps a test in one transaction, and `now()` is the TRANSACTION timestamp
 * -- deliberately so, since the send path relies on it being identical across statements. The
 * consequence for a test is that every row written during it shares one `updated_at`, so a
 * cursor cannot separate "before" from "after" by wall clock.
 *
 * Ageing the state already written and returning a cursor between then and now restores the
 * distinction the way real elapsed time would.
 */
function agePriorState(string $by = '1 hour', string $cursorAt = '30 minutes'): string
{
    foreach (['conversations', 'participants', 'users'] as $table) {
        DB::update("UPDATE {$table} SET updated_at = now() - interval '{$by}'");
    }

    return (string) DB::selectOne("SELECT (now() - interval '{$cursorAt}') AS t")->t;
}

/**
 * `POST /sync`. An empty cursor list is the cold-start case, and every participation the
 * client did not name is served from first sight.
 *
 * @param  array<int, int>  $cursors  conversation id => exclusive since_rev
 * @return array<string, mixed>
 */
function sync(string $token, array $cursors = [], ?int $limit = null): array
{
    $d = ['cursors' => array_map(fn ($cid, $rev) => ['cid' => $cid, 'since_rev' => $rev],
        array_keys($cursors), array_values($cursors))];

    if ($limit !== null) {
        $d['limit'] = $limit;
    }

    return test()->withToken($token)
        ->postJson('/api/v1/sync', ['v' => 1, 't' => 'sync.request', 'd' => $d])
        ->assertOk()
        ->json();
}

/**
 * @param  array<string, mixed>  $payload
 * @return array<string, mixed>|null
 */
function batchFor(array $payload, int $cid): ?array
{
    foreach ($payload['d']['batches'] as $batch) {
        if ($batch['cid'] === $cid) {
            return $batch;
        }
    }

    return null;
}

/** @param  array<string, mixed>  $extra */
function send(string $token, int $cid, string $body, ?string $clientId = null, array $extra = []): TestResponse
{
    return test()->withToken($token)->postJson("/api/v1/conversations/{$cid}/messages", array_merge([
        'v' => 1,
        't' => 'msg.send',
        'client_id' => $clientId ?? (string) Str::uuid(),
        'cid' => (string) $cid,
        'd' => ['type' => 'text', 'body' => $body],
    ], $extra));
}

/**
 * `GET /search`. Declared here rather than in one of the seven files that search, for the
 * reason `conversationIn()` is: a helper declared in a test file is visible only to files
 * loaded into the same process, which is every file in a serial run and an arbitrary subset
 * under `--parallel`.
 *
 * Named `searchApi` rather than `search` deliberately -- a bare `search()` in the global
 * namespace is exactly the collision that turns a parallel run into a fatal redeclaration error
 * nobody can reproduce serially.
 *
 * @param  array<string, mixed>  $query
 */
function searchApi(string $token, string $text, array $query = []): TestResponse
{
    return test()->withToken($token)
        ->getJson('/api/v1/search?'.http_build_query(['text' => $text] + $query));
}

/**
 * The message ids a search returned, in wire order.
 *
 * @param  array<string, mixed>  $query
 * @return list<int>
 */
function searchIds(string $token, string $text, array $query = []): array
{
    $payload = searchApi($token, $text, $query)->assertOk()->json();

    return array_map(
        static fn (array $result): int => (int) $result['message']['id'],
        $payload['results'],
    );
}

/**
 * `PUT /messages/{id}/reaction` -- a set, carrying the desired end state.
 *
 * Declared here rather than in one of the five files that react, for the reason
 * `conversationIn()` is: a helper declared in a test file is visible only to files loaded into
 * the same process, which is every file in a serial run and an arbitrary subset under
 * --parallel.
 */
function react(string $token, int $messageId, mixed $emoji): TestResponse
{
    return test()->withToken($token)->putJson("/api/v1/messages/{$messageId}/reaction", [
        'v' => 1,
        't' => 'msg.react',
        'd' => ['emoji' => $emoji],
    ]);
}

/**
 * `DELETE /messages/{id}/reaction` -- a clear, which reads no request body at all. That is
 * what makes it unreachable from a malformed set: the verb is the whole operation.
 */
function clearReaction(string $token, int $messageId): TestResponse
{
    return test()->withToken($token)->deleteJson("/api/v1/messages/{$messageId}/reaction");
}

/* starred */

/**
 * `PUT /messages/{id}/star` -- set the mark, idempotent.
 *
 * Declared here rather than in one of the three files that star, for the reason
 * `conversationIn()` is: a helper declared in a test file is visible only to files loaded into
 * the same process, which is every file in a serial run and an arbitrary subset under
 * --parallel.
 */
function star(string $token, int $messageId): TestResponse
{
    return test()->withToken($token)->putJson("/api/v1/messages/{$messageId}/star");
}

/** `DELETE /messages/{id}/star` -- clear the mark, idempotent, and it cannot fail. */
function unstar(string $token, int $messageId): TestResponse
{
    return test()->withToken($token)->deleteJson("/api/v1/messages/{$messageId}/star");
}

/**
 * `GET /starred`. Search's list shape, so this is `searchApi()`'s twin.
 *
 * @param  array<string, mixed>  $query
 */
function starredApi(string $token, array $query = []): TestResponse
{
    return test()->withToken($token)
        ->getJson('/api/v1/starred'.($query === [] ? '' : '?'.http_build_query($query)));
}

/**
 * The message ids the starred list returned, in wire order -- the shape nearly every assertion
 * about the list wants. `searchIds()`' twin, and named for the same collision-avoidance reason
 * `searchApi()` is.
 *
 * @param  array<string, mixed>  $query
 * @return list<int>
 */
function starredIds(string $token, array $query = []): array
{
    return array_map(
        static fn (array $entry): int => (int) $entry['message']['id'],
        starredApi($token, $query)->assertOk()->json('results'),
    );
}

/* end starred */

/* presence */

function presenceApi(string $token, int|string $userId): TestResponse
{
    return test()->withToken($token)->getJson("/api/v1/users/{$userId}/presence");
}

/**
 * The decoded `presence` object -- `{state}` or `{state, last_seen_at}`.
 *
 * @return array<string, mixed>
 */
function presenceOf(string $token, int|string $userId): array
{
    return presenceApi($token, $userId)->assertOk()->json('presence');
}

/** `PUT /me/presence-visibility` -- 'everyone' or 'nobody', answering the stored value. */
function presenceSetVisibility(string $token, string $visibility): TestResponse
{
    return test()->withToken($token)->putJson('/api/v1/me/presence-visibility', [
        'visibility' => $visibility,
    ]);
}

/** `GET /me/presence-visibility`. */
function presenceGetVisibility(string $token): TestResponse
{
    return test()->withToken($token)->getJson('/api/v1/me/presence-visibility');
}

/**
 * `PUT /blocks/{userId}`. A near-twin of `BlockTest`'s own local `blockUser()`, and
 * deliberately a second declaration rather than a shared one: that helper lives in a test
 * FILE, so it is visible to these files in a serial run and to an arbitrary subset of them
 * under --parallel. Prefixed, so both can exist.
 */
function presenceBlock(string $token, int $userId): void
{
    test()->withToken($token)->putJson("/api/v1/blocks/{$userId}")->assertNoContent();
}

/** @return array{token: string, id: int, device_id: int} */
function presencePeer(string $token, string $email, string $username): array
{
    ['token' => $peer, 'device_id' => $deviceId, 'user' => $user] = signIn($email, $username);

    $cid = (int) test()->withToken($token)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $user->id])
        ->assertOk()
        ->json('conversation.id');

    acceptConversation($peer, $cid)->assertNoContent();

    return ['token' => $peer, 'id' => (int) $user->id, 'device_id' => $deviceId];
}

/**
 * Move a user's devices to an exact instant. The presence answer is `MAX(last_seen_at)` over
 * the non-revoked ones, so this is how a test chooses between the "present" and "last seen"
 * arms without waiting three minutes.
 *
 * Safe only for a user who makes NO further authenticated requests: `TouchDeviceLastSeen`
 * would pull the value back to `now()` on the next one.
 */
function presenceAgeDevices(int $userId, string $expression, ?int $deviceId = null): void
{
    $sql = "UPDATE devices SET last_seen_at = {$expression} WHERE user_id = :id";

    if ($deviceId !== null) {
        $sql .= ' AND id = :device';
    }

    DB::update($sql, $deviceId === null ? ['id' => $userId] : ['id' => $userId, 'device' => $deviceId]);
}

/* end presence */

/**
 * Records what would go on the wire, so the fan-out payload -- and the number of publish calls
 * it took -- can be asserted without a live Reverb.
 *
 * Note that this double does NOT inherit `PusherBroadcaster`'s internal chunk-by-100, so the
 * call count it observes is exactly the one `Jobs\FanOutMessage` made. That is the point: it
 * measures our chunking, not the framework's.
 */
function recordBroadcasts(): object
{
    $recorder = new class extends Broadcaster
    {
        /** @var list<array{channels: array, event: string, payload: array}> */
        public array $sent = [];

        public function auth($request) {}

        public function validAuthenticationResponse($request, $result) {}

        public function broadcast(array $channels, $event, array $payload = []): void
        {
            $this->sent[] = ['channels' => $channels, 'event' => $event, 'payload' => $payload];
        }
    };

    Broadcast::extend('recorder', fn () => $recorder);
    config()->set('broadcasting.connections.recorder', ['driver' => 'recorder']);
    config()->set('broadcasting.default', 'recorder');
    Broadcast::forgetDrivers();

    return $recorder;
}

/**
 * A broadcaster double whose `broadcast()` always throws
 * `Illuminate\Broadcasting\BroadcastException` -- the same exception
 * `PusherBroadcaster::broadcast()` throws when the Reverb HTTP API is unreachable or answers a
 * non-2xx. Used to prove that a `ShouldBroadcastNow` dispatch inside an `afterCommit` callback
 * ( `ConnectionRevoked`, fired from `RevokeDevice`) cannot take the REST of that callback chain
 * down with it.
 */
function throwingBroadcaster(): void
{
    $broadcaster = new class extends Broadcaster
    {
        public function auth($request) {}

        public function validAuthenticationResponse($request, $result) {}

        public function broadcast(array $channels, $event, array $payload = []): void
        {
            throw new BroadcastException('reverb unreachable (test double)');
        }
    };

    Broadcast::extend('throwing', fn () => $broadcaster);
    config()->set('broadcasting.connections.throwing', ['driver' => 'throwing']);
    config()->set('broadcasting.default', 'throwing');
    Broadcast::forgetDrivers();
}

/**
 * Creates a group through the endpoint. Declared here rather than in a test file for the
 * reason `conversationIn()` is: a helper declared in a test file is visible only to files
 * loaded into the same process, which is every file in a serial run and an arbitrary subset
 * under --parallel.
 *
 * @param  list<string>  $usernames
 */
function createGroup(
    string $token,
    array $usernames = [],
    string $title = 'Sunday football',
    ?string $key = null,
    ?string $avatarUrl = null,
): TestResponse {
    return test()->withToken($token)->postJson('/api/v1/conversations/groups', [
        'title' => $title,
        'avatar_url' => $avatarUrl,
        'usernames' => $usernames,
        'creation_key' => $key ?? (string) Str::uuid(),
    ]);
}

/**
 * A group avatar reference this server would have minted: `config('app.url')` + `GET
 * /avatars/{key}`.
 */
function mintedAvatarUrl(string $name = 'x'): string
{
    $h = md5($name);
    $uuid = substr($h, 0, 8).'-'.substr($h, 8, 4).'-'.substr($h, 12, 4).'-'.substr($h, 16, 4).'-'.substr($h, 20, 12);

    return UploadAvatar::url(substr($uuid, 0, 2).'/'.$uuid);
}

/** @return array<string, mixed> */
function groupState(int $conversationId): array
{
    return [
        'conversation' => (array) DB::table('conversations')
            ->where('id', $conversationId)
            ->select('last_seq', 'last_rev', 'updated_at', 'title', 'avatar_url')
            ->first(),
        'participants' => DB::table('participants')
            ->where('conversation_id', $conversationId)
            ->orderBy('user_id')
            ->get()
            ->map(fn ($row) => (array) $row)
            ->all(),
        'messages' => DB::table('messages')->where('conversation_id', $conversationId)->count(),
    ];
}

/**
 * The decoded system-message bodies of a conversation, in `seq` order, each paired with its
 * `seq` -- the shape nearly every membership assertion wants.
 *
 * @return list<array<string, mixed>>
 */
function systemEvents(int $conversationId): array
{
    return DB::table('messages')
        ->where('conversation_id', $conversationId)
        ->where('type', 'system')
        ->orderBy('seq')
        ->get(['seq', 'body'])
        ->map(fn ($row) => ['seq' => (int) $row->seq] + json_decode((string) $row->body, true))
        ->all();
}

/**
 * A Firebase Messaging double that records what was sent, or throws what it was told to. No
 * test may resolve the real client: there is no service-account JSON in any test environment,
 * and a test that reached FCM would be sending real pushes from CI.
 *
 * @return ArrayObject<int, array<string, mixed>>
 */
function fakeMessaging(?Throwable $throw = null): ArrayObject
{
    $sent = new ArrayObject;

    $mock = Mockery::mock(Messaging::class);

    if ($throw !== null) {
        $mock->shouldReceive('send')->andThrow($throw);
    } else {
        $mock->shouldReceive('send')->andReturnUsing(function ($message) use ($sent) {
            $sent[] = $message instanceof Message ? $message->jsonSerialize() : (array) $message;

            return [];
        });
    }

    app()->instance(Messaging::class, $mock);

    return $sent;
}

/**
 * A timestamp the DATABASE will consider already past, for a row a test wants expired:
 * `update(['expires_at' => justExpired()])`.
 *
 * `now()->subSecond()` is the obvious way to write this and it is subtly wrong. Postgres
 * `now()` is the TRANSACTION timestamp, frozen when the transaction opens -- and
 * RefreshDatabase opens one transaction per test, before the body runs. Every expiry check in
 * the app is SQL of the form `expires_at > now()`, so it compares against that frozen instant,
 * while `now()->subSecond()` is PHP's clock at the moment the line executes. The row is only
 * "expired" if the test reached that line within one second of its transaction opening.
 */
function justExpired(string $ago = '1 second'): Expression
{
    return DB::raw("now() - interval '{$ago}'");
}

/*
 * Poll helpers
 *
 * These are here rather than in PollSendTest.php, where they were written, because
 * ContactLocationTest, MentionTest, PinTest and PollVoteTest all call them. Serially that
 * worked by accident: PHPUnit loads every test file into one process, so by the time any caller
 * ran, PollSendTest.php had been included and the functions existed. Under --parallel a worker
 * loads only the files assigned to it, so a worker given PollVoteTest and not PollSendTest died
 * with "Call to undefined function pollSend()" -- 24 errors from a suite that is green
 * serially.
 */

/**
 * A poll send. Mirrors `send()` above but carries `d.poll` and a type, which `send()`'s fixed
 * `d` cannot express.
 *
 * @param  array<int, string>|null  $options
 * @param  array<string, mixed>  $pollExtra
 */
function pollSend(
    string $token,
    int $cid,
    string $question,
    ?array $options = ['Chai', 'Coffee'],
    array $pollExtra = [],
    ?string $clientId = null,
): TestResponse {
    $poll = $options === null ? $pollExtra : array_merge(['options' => $options], $pollExtra);

    return test()->withToken($token)->postJson("/api/v1/conversations/{$cid}/messages", [
        'v' => 1,
        't' => 'msg.send',
        'client_id' => $clientId ?? (string) Str::uuid(),
        'cid' => (string) $cid,
        'd' => ['type' => 'poll', 'body' => $question, 'poll' => $poll],
    ]);
}

/** The serialised message row as a reader's device receives it. */
function pollMessage(string $token, int $cid, int $messageId): ?array
{
    $response = test()->withToken($token)->postJson('/api/v1/sync', [
        'cursors' => [['cid' => (string) $cid, 'since_rev' => 0]],
    ]);

    foreach ($response->json('d.batches') ?? [] as $batch) {
        foreach ($batch['messages'] ?? [] as $message) {
            if ((int) $message['id'] === $messageId) {
                return $message;
            }
        }
    }

    return null;
}
