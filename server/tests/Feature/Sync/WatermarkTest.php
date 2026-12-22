<?php

declare(strict_types=1);

use App\Events\DeliveredUpdated;
use App\Events\ReadUpdated;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;

function watermark(int $conversationId, int $userId): object
{
    return DB::table('participants')
        ->where('conversation_id', $conversationId)->where('user_id', $userId)->first();
}

it('advances the read watermark in bulk, once, with one timestamp', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    foreach (range(1, 50) as $i) {
        send($ravi, $cid, "m{$i}")->assertStatus(201);
    }

    expect((int) watermark($cid, $ashaId)->last_read_seq)->toBe(0);

    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 50]])
        ->assertNoContent();

    $row = watermark($cid, $ashaId);

    expect((int) $row->last_read_seq)->toBe(50)
        ->and($row->last_read_at)->not->toBeNull()
        // Read implies delivered.
        ->and((int) $row->last_delivered_seq)->toBe(50);
});

it('is a no-op at or below the watermark, changing neither seq nor timestamp', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    foreach (range(1, 5) as $i) {
        send($ravi, $cid, "m{$i}")->assertStatus(201);
    }

    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 5]])
        ->assertNoContent();

    $before = watermark($cid, $ashaId);

    Event::fake([ReadUpdated::class, DeliveredUpdated::class]);

    // A second device reporting a lower position must not retract.
    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 2]])
        ->assertNoContent();
    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 5]])
        ->assertNoContent();

    $after = watermark($cid, $ashaId);

    expect((int) $after->last_read_seq)->toBe(5)
        ->and($after->last_read_at)->toBe($before->last_read_at);

    Event::assertNotDispatched(ReadUpdated::class);
    Event::assertNotDispatched(DeliveredUpdated::class);
});

it('clamps an advance above the conversation frontier', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    foreach (range(1, 3) as $i) {
        send($ravi, $cid, "m{$i}")->assertStatus(201);
    }

    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 900]])
        ->assertNoContent();
    expect((int) watermark($cid, $ashaId)->last_read_seq)->toBe(3);

    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/delivered", ['d' => ['seq' => 900]])
        ->assertNoContent();
    expect((int) watermark($cid, $ashaId)->last_delivered_seq)->toBe(3);
});

it('keeps the delivered watermark monotonic regardless of arrival order', function (array $order) {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    foreach (range(1, 10) as $i) {
        send($ravi, $cid, "m{$i}")->assertStatus(201);
    }

    foreach ($order as $seq) {
        $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/delivered", ['d' => ['seq' => $seq]])
            ->assertNoContent();
    }

    expect((int) watermark($cid, $ashaId)->last_delivered_seq)->toBe(9);
})->with([
    'ascending' => [[4, 9]],
    'descending' => [[9, 4]],
]);

it('never puts a message in a read-but-not-delivered state', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    foreach (range(1, 10) as $i) {
        send($ravi, $cid, "m{$i}")->assertStatus(201);
    }

    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/delivered", ['d' => ['seq' => 4]])
        ->assertNoContent();

    Event::fake([DeliveredUpdated::class, ReadUpdated::class]);

    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 8]])
        ->assertNoContent();

    $row = watermark($cid, $ashaId);

    expect((int) $row->last_read_seq)->toBe(8)
        ->and((int) $row->last_delivered_seq)->toBe(8);

    // The implied delivery advance fans out exactly as a read advance does.
    Event::assertDispatched(ReadUpdated::class);
    Event::assertDispatched(DeliveredUpdated::class);
});

it('does not restamp delivered_at when read advances behind an already-higher delivered', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    foreach (range(1, 10) as $i) {
        send($ravi, $cid, "m{$i}")->assertStatus(201);
    }

    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/delivered", ['d' => ['seq' => 10]])
        ->assertNoContent();

    $before = watermark($cid, $ashaId);

    Event::fake([DeliveredUpdated::class]);

    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 5]])
        ->assertNoContent();

    $after = watermark($cid, $ashaId);

    expect((int) $after->last_read_seq)->toBe(5)
        ->and((int) $after->last_delivered_seq)->toBe(10)
        ->and($after->last_delivered_at)->toBe($before->last_delivered_at);

    Event::assertNotDispatched(DeliveredUpdated::class);
});

it('marks unread as a flag: no watermark moves backwards, and no watermark frame is sent', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    foreach (range(1, 10) as $i) {
        send($ravi, $cid, "m{$i}")->assertStatus(201);
    }

    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 10]])
        ->assertNoContent();

    $before = watermark($cid, $ashaId);

    Event::fake([ReadUpdated::class, DeliveredUpdated::class]);

    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/unread", ['d' => ['from_seq' => 6]])
        ->assertNoContent();

    $after = watermark($cid, $ashaId);

    expect((bool) $after->marked_unread)->toBeTrue()
        ->and((int) $after->last_read_seq)->toBe(10)
        ->and($after->last_read_at)->toBe($before->last_read_at)
        ->and((int) $after->last_delivered_seq)->toBe((int) $before->last_delivered_seq)
        ->and($after->last_delivered_at)->toBe($before->last_delivered_at);

    Event::assertNotDispatched(ReadUpdated::class);
    Event::assertNotDispatched(DeliveredUpdated::class);
});

it('fans a read advance out to every participant including the actor own devices', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    send($ravi, $cid, 'hey')->assertStatus(201);

    Event::fake([ReadUpdated::class]);

    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 1]])
        ->assertNoContent();

    Event::assertDispatched(ReadUpdated::class, function (ReadUpdated $event) use ($raviId, $ashaId) {
        $channels = array_map(fn ($c) => (string) $c, $event->broadcastOn());

        return $event->broadcastAs() === 'read.update'
            && $event->queue === 'fanout'
            && $event->payload['user_id'] === $ashaId
            && $event->broadcastWith()['d']['seq'] === 1
            && in_array('private-user.'.$raviId, $channels, true)
            && in_array('private-user.'.$ashaId, $channels, true);
    });
});

it('fails a watermark request for a conversation the caller cannot see like one that does not exist', function (string $path, array $body) {
    ['ravi' => $ravi] = pair();
    ['token' => $asha] = signIn('asha2@example.com', 'asha2');
    ['user' => $bo] = signIn('bo@example.com', 'bo_carter');

    $foreign = (int) $this->withToken($asha)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $bo->id])
        ->json('conversation.id');

    $onForeign = $this->withToken($ravi)->postJson("/api/v1/conversations/{$foreign}/{$path}", $body);
    $onNothing = $this->withToken($ravi)->postJson("/api/v1/conversations/999999/{$path}", $body);

    $onForeign->assertStatus(404)->assertJsonPath('error.code', 'not_found');
    expect($onForeign->getContent())->toBe($onNothing->getContent());
})->with([
    'read' => ['read', ['d' => ['seq' => 1]]],
    'delivered' => ['delivered', ['d' => ['seq' => 1]]],
    'unread' => ['unread', ['d' => ['from_seq' => 1]]],
]);

it('never allocates a rev, writes a message, or moves last_rev on any watermark path', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    foreach (range(1, 5) as $i) {
        send($ravi, $cid, "m{$i}")->assertStatus(201);
    }

    $before = DB::table('conversations')->find($cid);
    $messagesBefore = DB::table('messages')->where('conversation_id', $cid)->get()->toArray();

    DB::enableQueryLog();
    DB::flushQueryLog();

    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 5]])->assertNoContent();
    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/delivered", ['d' => ['seq' => 5]])->assertNoContent();
    $this->withToken($asha)->postJson("/api/v1/conversations/{$cid}/unread", ['d' => ['from_seq' => 3]])->assertNoContent();

    $queries = DB::getQueryLog();
    DB::disableQueryLog();

    $after = DB::table('conversations')->find($cid);

    expect((int) $after->last_rev)->toBe((int) $before->last_rev)
        ->and((int) $after->last_seq)->toBe((int) $before->last_seq)
        ->and(DB::table('messages')->where('conversation_id', $cid)->get()->toArray())->toEqual($messagesBefore);

    foreach ($queries as $query) {
        $sql = strtolower($query['query']);

        expect($sql)->not->toContain('update messages')
            ->and($sql)->not->toContain('insert into messages')
            ->and($sql)->not->toContain('update conversations');
    }
});

it('excludes a peer who deleted their account from the read and delivered fan-out audience', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    send($asha, $cid, 'hi')->assertStatus(201);

    $this->withToken($asha)->deleteJson('/api/v1/users/me', ['confirm' => 'asha'])->assertNoContent();

    Event::fake([ReadUpdated::class, DeliveredUpdated::class]);

    $this->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 1]])
        ->assertNoContent();

    Event::assertDispatched(ReadUpdated::class, fn (ReadUpdated $e) => $e->userIds === [$raviId]);
    Event::assertDispatched(DeliveredUpdated::class, fn (DeliveredUpdated $e) => $e->userIds === [$raviId]);
});
