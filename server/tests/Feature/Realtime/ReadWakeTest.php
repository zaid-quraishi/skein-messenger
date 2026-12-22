<?php

declare(strict_types=1);

use App\Jobs\SendPushNotification;
use App\Jobs\SendReadWake;
use Illuminate\Contracts\Queue\ShouldBeUnique;
use Illuminate\Queue\Attributes\DebounceFor;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;
use Kreait\Firebase\Contract\Messaging;

function rwkToken(int $deviceId, string $token): void
{
    DB::update('UPDATE devices SET push_token = :t WHERE id = :id', ['t' => $token, 'id' => $deviceId]);
}

function rwkLive(int $deviceId): void
{
    DB::update(
        'UPDATE devices SET socket_connected_at = now(), last_seen_at = now() WHERE id = :id',
        ['id' => $deviceId],
    );
}

/**
 * Runs every push job that is due NOW on the real database queue, the way a worker keeping up
 * with the queue would. A real connection rather than `sync` or `Queue::fake`, because the
 * rate bound is a property of what a worker does with the jobs: `sync` runs each at once, and
 * the fake runs none. The database queue compares `available_at` against Carbon's clock, so
 * `travel()` is how a test lets a delayed job come due.
 */
function rwkDrain(): void
{
    expect(test()->artisan('queue:work', [
        'connection' => 'database',
        '--queue' => 'push',
        '--stop-when-empty' => true,
        '--memory' => 4096,
    ])->run())->toBe(0);
}

/**
 * The read wakes that reached FCM, as (token, conversation) pairs.
 *
 * @param  ArrayObject<int, array<string, mixed>>  $sent
 * @return list<array{token: string, read_cid: string}>
 */
function rwkReadWakes(ArrayObject $sent): array
{
    $wakes = array_values(array_map(
        fn (array $m) => ['token' => (string) $m['token'], 'read_cid' => (string) $m['data']['read_cid']],
        array_filter($sent->getArrayCopy(), fn (array $m) => ($m['data']['t'] ?? null) === 'r'),
    ));

    usort($wakes, fn (array $x, array $y) => [$x['token'], $x['read_cid']] <=> [$y['token'], $y['read_cid']]);

    return $wakes;
}

/** @return list<array{device: int, cid: int}> */
function rwkQueued(): array
{
    return Queue::pushed(SendReadWake::class)
        ->map(fn (SendReadWake $job) => ['device' => $job->deviceId, 'cid' => $job->conversationId])
        ->sortBy('device')
        ->values()
        ->all();
}

it('carries a type marker and the conversation under read_cid, and nothing else, at normal priority', function () {
    ['cid' => $cid] = pair();
    $deviceId = (int) DB::table('devices')->orderBy('id')->value('id');
    rwkToken($deviceId, 'fcm-phone');

    $sent = fakeMessaging();

    (new SendReadWake($deviceId, $cid))->handle(app(Messaging::class));

    expect($sent)->toHaveCount(1);

    $message = $sent[0];

    expect($message)->not->toHaveKey('notification')
        ->and($message['data'])->toBe(['t' => 'r', 'read_cid' => (string) $cid])
        ->and($message['android']['priority'])->toBe('NORMAL')
        ->and($message['android']['ttl'])->toBe('86400s')
        // Its own collapse key: it must not share one with the message wake.
        ->and($message['android']['collapse_key'])->toBe('skein-read')
        ->and(config('skein.push.read_collapse_key'))->toBe('skein-read');

    $raw = json_encode($message);

    foreach (['seq', 'rev', 'message_id', 'sender', 'body', 'preview', 'count', 'title', '"cid"'] as $forbidden) {
        expect($raw)->not->toContain($forbidden);
    }
});

it('wakes only the reader\'s own sleeping devices that hold a token', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $phone = (int) DB::table('devices')->join('users', 'users.id', '=', 'devices.user_id')
        ->where('users.username', 'asha')->value('devices.id');
    ['device_id' => $laptop] = signIn('asha@example.com', null, 'Laptop');
    ['device_id' => $tablet] = signIn('asha@example.com', null, 'Tablet');
    ['device_id' => $old] = signIn('asha@example.com', null, 'Old phone');
    ['device_id' => $bare] = signIn('asha@example.com', null, 'No token');
    $peerPhone = (int) DB::table('devices')->join('users', 'users.id', '=', 'devices.user_id')
        ->where('users.username', 'ravi_k')->value('devices.id');

    rwkToken($phone, 'fcm-asha-phone');       // asleep, token: woken
    rwkToken($laptop, 'fcm-asha-laptop');
    rwkLive($laptop);                         // live socket: learns from the frame, not woken
    rwkToken($tablet, 'fcm-asha-tablet');     // asleep, token: woken
    DB::update('UPDATE devices SET revoked_at = now() WHERE id = :id', ['id' => $old]); // revoked: never
    rwkToken($peerPhone, 'fcm-ravi-phone');   // the peer: never woken by her read

    fakeMessaging(); // the send's own message wakes run on the sync queue
    send($ravi, $cid, 'hey')->assertCreated();

    Queue::fake([SendReadWake::class]);

    test()->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 1]])->assertNoContent();

    $expected = [
        ['device' => $phone, 'cid' => $cid],
        ['device' => $tablet, 'cid' => $cid],
    ];
    usort($expected, fn ($x, $y) => $x['device'] <=> $y['device']);

    expect(rwkQueued())->toBe($expected)
        ->and($bare)->toBeGreaterThan(0);
});

it('queues nothing for a read that moved nothing', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $phone = (int) DB::table('devices')->join('users', 'users.id', '=', 'devices.user_id')
        ->where('users.username', 'asha')->value('devices.id');
    rwkToken($phone, 'fcm-asha-phone');

    fakeMessaging();
    send($ravi, $cid, 'hey')->assertCreated();
    test()->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 1]])->assertNoContent();

    Queue::fake([SendReadWake::class]);

    test()->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 1]])->assertNoContent();

    Queue::assertNotPushed(SendReadWake::class);
});

it('wakes the reader for a group read too', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'device_id' => $phone] = signIn('asha@example.com', 'asha');
    rwkToken($phone, 'fcm-asha-phone');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');
    fakeMessaging();
    send($ravi, $cid, 'hey')->assertCreated();
    $seq = (int) DB::table('conversations')->where('id', $cid)->value('last_seq');

    Queue::fake([SendReadWake::class]);

    test()->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => $seq]])->assertNoContent();

    expect(rwkQueued())->toBe([['device' => $phone, 'cid' => $cid]]);
});

it('is debounced per device and chat, never unique, and leaves the message wake alone', function () {
    $wake = new SendReadWake(7, 42);
    $attribute = (new ReflectionClass(SendReadWake::class))->getAttributes(DebounceFor::class)[0]->newInstance();

    // The debounce keys on `debounceId()`, not `uniqueId()`: without it every read wake would
    // share one key and all but the newest would be dropped.
    expect($wake->debounceId())->toBe('push:7:42:r')
        ->and($attribute->debounceFor)->toBe(20)
        ->and($attribute->maxWait)->toBe(60)
        // A unique lock bounds nothing once the job has run, and a debounced job may not be
        // unique at all (`PendingDispatch` throws).
        ->and($wake)->not->toBeInstanceOf(ShouldBeUnique::class)
        ->and($wake->queue)->toBe('push')
        // The message wake's uniqueness id is untouched.
        ->and((new SendPushNotification(7, 42))->uniqueId())->toBe('push:7:42');
});

it('never suppresses a message wake, and is not suppressed by one', function () {
    ['cid' => $cid, 'phone' => $phone] = rwkBurstWorld();

    $sent = fakeMessaging();
    config(['queue.default' => 'database']);

    // A message wake and a read wake for the same device and chat, both on the real queue: the
    // message wake's unique lock and the read wake's debounce key are separate, so both reach
    // FCM.
    SendPushNotification::dispatch($phone, $cid);
    SendReadWake::dispatch($phone, $cid);

    rwkDrain();
    $this->travel(21)->seconds();
    rwkDrain();

    $types = array_map(fn (array $m) => $m['data']['t'], $sent->getArrayCopy());
    sort($types);

    expect($types)->toBe(['m', 'r']);
});

/*
 * The rate bound, on a real queue
 *
 * A burst of reads on one chat -- the browser posts `/read` for each message it renders while
 * focused -- must not become a burst of wakes to the phone in the pocket.
 */

/** @return array{ravi: string, browser: string, cid: int, phone: int} */
function rwkBurstWorld(): array
{
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $phone = (int) DB::table('devices')->join('users', 'users.id', '=', 'devices.user_id')
        ->where('users.username', 'asha')->orderBy('devices.id')->value('devices.id');
    rwkToken($phone, 'fcm-asha-phone');

    // The reading device: signed in, no push token, so it is never a target.
    ['token' => $browser] = signIn('asha@example.com', null, 'Browser');

    return ['ravi' => $ravi, 'browser' => $browser, 'cid' => $cid, 'phone' => $phone];
}

it('sends one read wake for three reads inside the window', function () {
    ['ravi' => $ravi, 'browser' => $browser, 'cid' => $cid] = rwkBurstWorld();

    $sent = fakeMessaging();

    foreach (range(1, 3) as $i) {
        send($ravi, $cid, "m{$i}")->assertCreated();
    }

    // From here the push queue is a real one.
    config(['queue.default' => 'database']);

    foreach ([1, 2, 3] as $seq) {
        test()->withToken($browser)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => $seq]])
            ->assertNoContent();
        rwkDrain();
        $this->travel(2)->seconds();
    }

    $this->travel(21)->seconds();
    rwkDrain();

    expect(rwkReadWakes($sent))->toBe([['token' => 'fcm-asha-phone', 'read_cid' => (string) $cid]]);
});

it('bounds each device and each chat on its own', function () {
    ['ravi' => $ravi, 'browser' => $browser, 'cid' => $cid] = rwkBurstWorld();
    ['device_id' => $tablet] = signIn('asha@example.com', null, 'Tablet');
    rwkToken($tablet, 'fcm-asha-tablet');

    ['token' => $bo, 'user' => $boUser] = signIn('bo@example.com', 'bo_carter');
    $asha = (int) DB::table('users')->where('username', 'asha')->value('id');
    $other = (int) test()->withToken($bo)->postJson('/api/v1/conversations', ['peer_user_id' => $asha])
        ->assertOk()->json('conversation.id');
    test()->withToken($browser)->postJson("/api/v1/conversations/{$other}/accept")->assertNoContent();

    $sent = fakeMessaging();

    foreach (range(1, 3) as $i) {
        send($ravi, $cid, "m{$i}")->assertCreated();
    }
    send($bo, $other, 'hello')->assertCreated();

    config(['queue.default' => 'database']);

    foreach ([[$cid, 1], [$cid, 2], [$other, 1], [$cid, 3]] as [$conversation, $seq]) {
        test()->withToken($browser)->postJson("/api/v1/conversations/{$conversation}/read", ['d' => ['seq' => $seq]])
            ->assertNoContent();
        rwkDrain();
        $this->travel(2)->seconds();
    }

    $this->travel(21)->seconds();
    rwkDrain();

    // One per device per chat: the burst on one chat never swallows the other chat's wake, and
    // one device's wake never swallows another's.
    $expected = [
        ['token' => 'fcm-asha-phone', 'read_cid' => (string) $cid],
        ['token' => 'fcm-asha-phone', 'read_cid' => (string) $other],
        ['token' => 'fcm-asha-tablet', 'read_cid' => (string) $cid],
        ['token' => 'fcm-asha-tablet', 'read_cid' => (string) $other],
    ];
    usort($expected, fn (array $x, array $y) => [$x['token'], $x['read_cid']] <=> [$y['token'], $y['read_cid']]);

    expect(rwkReadWakes($sent))->toBe($expected);
});

it('still wakes within a minute of the first read when reads never stop', function () {
    ['ravi' => $ravi, 'browser' => $browser, 'cid' => $cid] = rwkBurstWorld();

    $sent = fakeMessaging();

    foreach (range(1, 5) as $i) {
        send($ravi, $cid, "m{$i}")->assertCreated();
    }

    config(['queue.default' => 'database']);

    foreach ([1, 2, 3, 4, 5] as $seq) {
        test()->withToken($browser)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => $seq]])
            ->assertNoContent();
        rwkDrain();

        if ($seq < 5) {
            $this->travel(15)->seconds();
        }
    }

    // Sixty seconds after the first read, exactly one wake has gone.
    expect(rwkReadWakes($sent))->toBe([['token' => 'fcm-asha-phone', 'read_cid' => (string) $cid]]);

    // And nothing is left behind to follow it.
    $this->travel(21)->seconds();
    rwkDrain();

    expect(rwkReadWakes($sent))->toHaveCount(1);
});
