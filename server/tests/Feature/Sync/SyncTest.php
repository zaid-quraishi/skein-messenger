<?php

declare(strict_types=1);

use App\Actions\Messaging\CreateSystemMessage;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

/*
 * `sync()` and `batchFor()` live in tests/Pest.php: more than one file needs them now, and a
 * helper declared in a test file is visible only to the files loaded into the same process.
 */

it('returns inserts, edits and tombstones in one rev-ordered stream', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $first = (int) send($ravi, $cid, 'one')->json('d.message_id');
    send($asha, $cid, 'two')->assertStatus(201);
    $third = (int) send($ravi, $cid, 'three')->json('d.message_id');

    // A client that has everything so far.
    $cursor = (int) DB::table('conversations')->find($cid)->last_rev;

    $this->withToken($ravi)->patchJson("/api/v1/messages/{$first}", ['d' => ['body' => 'one!']])->assertOk();
    $this->withToken($ravi)->deleteJson("/api/v1/messages/{$third}")->assertOk();

    $batch = batchFor(sync($asha, [$cid => $cursor]), $cid);

    expect($batch['messages'])->toHaveCount(2)
        // Ordered by rev, so the edit to seq 1 follows nothing and precedes the tombstone of
        // seq 3.
        ->and(array_column($batch['messages'], 'seq'))->toBe([1, 3])
        ->and(array_column($batch['messages'], 'rev'))->toBe([4, 5])
        ->and($batch['messages'][0]['body'])->toBe('one!')
        ->and($batch['messages'][0]['edited_at'])->not->toBeNull()
        ->and($batch['messages'][1]['body'])->toBeNull()
        ->and($batch['messages'][1]['deleted_at'])->not->toBeNull()
        ->and($batch['has_more'])->toBeFalse()
        ->and($batch['last_rev'])->toBe(5)
        ->and($batch['last_seq'])->toBe(3);
});

it('treats since_rev as exclusive and makes an empty batch terminal', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    send($ravi, $cid, 'one')->assertStatus(201);

    $batch = batchFor(sync($asha, [$cid => 0]), $cid);
    expect($batch['messages'])->toHaveCount(1)->and($batch['last_rev'])->toBe(1);

    $terminal = batchFor(sync($asha, [$cid => 1]), $cid);

    expect($terminal['messages'])->toBe([])
        ->and($terminal['has_more'])->toBeFalse()
        // An empty batch reports the conversation's own frontier, so the cursor is already
        // correct and the loop stops.
        ->and($terminal['last_rev'])->toBe(1)
        ->and($terminal['last_seq'])->toBe(1);
});

it('bounds each conversation independently and never lets one starve another', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $busy] = pair();
    ['user' => $bo] = signIn('bo@example.com', 'bo_carter');

    $quiet = (int) $this->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $bo->id])
        ->json('conversation.id');

    foreach (range(1, 12) as $i) {
        send($ravi, $busy, "busy {$i}")->assertStatus(201);
    }

    send($ravi, $quiet, 'quiet one')->assertStatus(201);

    $payload = sync($ravi, [$busy => 0, $quiet => 0], limit: 5);

    $busyBatch = batchFor($payload, $busy);
    $quietBatch = batchFor($payload, $quiet);

    expect($busyBatch['messages'])->toHaveCount(5)
        ->and($busyBatch['has_more'])->toBeTrue()
        ->and($busyBatch['last_rev'])->toBe(5)
        // The busy conversation's limit did not consume the quiet one's share.
        ->and($quietBatch['messages'])->toHaveCount(1)
        ->and($quietBatch['has_more'])->toBeFalse()
        ->and($asha)->toBeString();
});

it('advances strictly on every non-empty batch until the loop terminates', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    foreach (range(1, 11) as $i) {
        send($ravi, $cid, "m{$i}")->assertStatus(201);
    }

    $cursor = 0;
    $seen = 0;
    $rounds = 0;

    do {
        $batch = batchFor(sync($ravi, [$cid => $cursor], limit: 3), $cid);
        $seen += count($batch['messages']);

        expect($batch['last_rev'])->toBeGreaterThanOrEqual($cursor);
        $cursor = $batch['last_rev'];
        $rounds++;
    } while ($batch['has_more'] && $rounds < 20);

    expect($seen)->toBe(11)->and($batch['has_more'])->toBeFalse();
});

it('serves an unnamed conversation from the beginning on first sight', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    send($ravi, $cid, 'hey')->assertStatus(201);

    // A client that names no cursor at all still receives everything.
    $payload = sync($ravi);

    expect(batchFor($payload, $cid)['messages'])->toHaveCount(1)
        ->and($payload['d']['dropped'])->toBe([]);
});

it('drops a cursor for a conversation the requester does not participate in, and serves the rest', function () {
    ['ravi' => $ravi, 'cid' => $mine] = pair();
    ['token' => $asha] = signIn('asha2@example.com', 'asha2');
    ['user' => $bo] = signIn('bo@example.com', 'bo_carter');

    $foreign = (int) $this->withToken($asha)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $bo->id])
        ->json('conversation.id');

    send($ravi, $mine, 'hey')->assertStatus(201);

    $payload = sync($ravi, [$mine => 0, $foreign => 0]);

    expect($payload['d']['dropped'])->toBe([$foreign])
        ->and(batchFor($payload, $foreign))->toBeNull()
        ->and(batchFor($payload, $mine)['messages'])->toHaveCount(1);
});

it('defers past the global row budget instead of returning empty batches', function () {
    ['ravi' => $ravi, 'cid' => $first] = pair();
    ['user' => $bo] = signIn('bo@example.com', 'bo_carter');

    $second = (int) $this->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $bo->id])
        ->json('conversation.id');

    foreach (range(1, 3) as $i) {
        send($ravi, $first, "a{$i}")->assertStatus(201);
        send($ravi, $second, "b{$i}")->assertStatus(201);
    }

    config()->set('skein.sync.response_row_budget', 3);

    $payload = sync($ravi, limit: 5);

    // Served in last_message_at DESC order; the rest are named, not emptied.
    expect($payload['d']['batches'])->toHaveCount(1)
        ->and($payload['d']['deferred'])->not->toBeEmpty();

    foreach ($payload['d']['batches'] as $batch) {
        expect($batch['messages'])->not->toBeEmpty();
    }

    foreach ($payload['d']['deferred'] as $cid) {
        expect(batchFor($payload, $cid))->toBeNull();
    }
});

it('returns messages only, with no conversation, participant, profile or watermark data', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    send($ravi, $cid, 'hey')->assertStatus(201);

    $payload = sync($ravi);

    expect($payload['t'])->toBe('sync.batch')
        ->and(array_keys($payload['d']))->toBe(['server_time', 'batches', 'deferred', 'dropped']);

    $raw = json_encode($payload);

    foreach (['last_read_seq', 'last_delivered_seq', 'participants', 'unread_count', 'username', 'pinned', 'muted_until'] as $forbidden) {
        expect($raw)->not->toContain($forbidden);
    }
});

it('carries client_id on every message so a pending row becomes an acked row in one upsert', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $clientId = (string) Str::uuid();
    send($ravi, $cid, 'hey', $clientId)->assertStatus(201);

    app(CreateSystemMessage::class)->handle($cid, SystemEvent::memberAdded($raviId, $ashaId));

    $messages = batchFor(sync($ravi), $cid)['messages'];

    expect($messages[0]['client_id'])->toBe($clientId)
        // System messages have none; the client keys those by id.
        ->and($messages[1]['client_id'])->toBeNull()
        ->and($messages[1]['type'])->toBe('system');
});

it('clamps the limit to the server ceiling', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    foreach (range(1, 5) as $i) {
        send($ravi, $cid, "m{$i}")->assertStatus(201);
    }

    config()->set('skein.sync.limit_max', 2);

    expect(batchFor(sync($ravi, [$cid => 0], limit: 500), $cid)['messages'])->toHaveCount(2);
});
