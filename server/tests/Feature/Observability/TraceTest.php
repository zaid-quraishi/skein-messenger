<?php

declare(strict_types=1);

use App\Models\Device;
use Illuminate\Support\Facades\Queue;
use Illuminate\Support\Str;
use Tests\Support\Sweeps;

/*
 * The end-to-end trace
 *
 * `client_id` is the trace id. Not X-Request-Id and not W3C traceparent: a request id changes
 * on retry, and with an offline outbox the retry IS the story. `client_id` is minted on-device
 * at compose time, is already in the envelope, and is stable across every attempt of one
 * logical send.
 *
 * This is the deliverable that makes "why did this message not arrive?" answerable, so what it
 * asserts is that one grep returns the whole path.
 */

/**
 * Reads every JSON log line the run produced, newest file first.
 *
 * ONLY TODAY'S DAILY FILE, and only this worker's — both bounds are load-bearing rather than
 * tidy, and `Sweeps::logFilesToday()` is where they are enforced and explained.
 *
 * @return list<array<string, mixed>>
 */
function logLines(): array
{
    $lines = [];

    foreach (Sweeps::logFilesToday() as $file) {
        foreach (file($file, FILE_IGNORE_NEW_LINES | FILE_SKIP_EMPTY_LINES) ?: [] as $line) {
            $decoded = json_decode($line, true);

            if (is_array($decoded)) {
                $lines[] = $decoded;
            }
        }
    }

    return $lines;
}

/**
 * The hops for one client_id, in the order they were written.
 *
 * @return list<string>
 */
function hopsFor(string $clientId): array
{
    return array_values(array_map(
        fn (array $line) => (string) $line['message'],
        array_filter(
            logLines(),
            fn (array $line) => ($line['context']['client_id'] ?? null) === $clientId
        )
    ));
}

beforeEach(function () {
    // No log-file cleanup. Monolog holds the handle open, so unlinking it mid-run fails on
    // Windows and, worse, leaves the logger writing to a deleted inode elsewhere. Isolation
    // comes from the client_id instead -- which is the property under test, so using it here
    // is not a shortcut.

    // The queue is `sync` here, so the push job runs inline and would resolve the real
    // Firebase client -- which does not exist in any test environment and, if it did, would
    // send real pushes from CI.
    fakeMessaging();
});

it('records every server hop for one client_id, in order', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    // A recipient device that is NOT live, so the fan-out job takes the push branch and both
    // push hops appear.
    Device::query()->where('user_id', $ashaId)->update([
        'socket_connected_at' => null,
        'last_seen_at' => now()->subHour(),
        'push_token' => 'fcm_'.Str::random(60),
    ]);

    $clientId = (string) Str::uuid();

    // The queue is `sync` in the test environment, so FanOutMessage runs inline and the
    // fan-out hops land in the same log the send did.
    send($ravi, $cid, 'a message that must be traceable', $clientId)->assertCreated();

    $hops = hopsFor($clientId);

    // Present. All four hops for one client_id, from one grep.
    expect($hops)->toContain('msg.received');
    expect($hops)->toContain('msg.committed');
    expect($hops)->toContain('fanout.socket');
    expect($hops)->toContain('fanout.push.queued');

    // `msg.received` is first, always: nothing about a send can be logged before the request
    // that carries it.
    expect(array_search('msg.received', $hops, true))->toBe(0);

    /*
     * The fan-out hops appear before `msg.committed`, and that is correct rather than a bug in
     * the ordering. `MessageCreated` is dispatched afterCommit from inside the send
     * transaction, so the listener fires the instant the transaction commits -- while
     * `msg.committed` is written after DB::transaction() has returned and the action has
     * computed tx_ms.
     *
     * Asserted explicitly so nobody "fixes" the log order later and quietly moves the dispatch
     * out of afterCommit, which is the single thing making "a rolled-back send fans out
     * nothing" true.
     */
    expect(array_search('fanout.socket', $hops, true))
        ->toBeLessThan(array_search('msg.committed', $hops, true));

    $committed = collect(logLines())->first(
        fn (array $l) => $l['message'] === 'msg.committed' && ($l['context']['client_id'] ?? null) === $clientId
    );

    expect($committed['context'])
        ->toHaveKeys(['client_id', 'sender_id', 'conversation_id', 'message_id', 'seq', 'rev', 'tx_ms']);
});

it('records the dedupe hop rather than a second commit when a send is retried', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $clientId = (string) Str::uuid();

    send($ravi, $cid, 'retried', $clientId)->assertCreated();
    send($ravi, $cid, 'retried', $clientId)->assertOk();

    $hops = hopsFor($clientId);

    // Exactly one commit, two receives, one dedupe: the retry is visible as a retry rather
    // than looking like a second message.
    expect(array_count_values($hops)['msg.received'] ?? 0)->toBe(2);
    expect(array_count_values($hops)['msg.committed'] ?? 0)->toBe(1);
    expect(array_count_values($hops)['msg.deduped'] ?? 0)->toBe(1);
});

it('writes no fan-out hop at all when the send never commits', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    Queue::fake();

    $clientId = (string) Str::uuid();

    send($ravi, $cid, "bad\0body", $clientId)->assertStatus(422);

    $hops = hopsFor($clientId);

    expect($hops)->toContain('msg.received');
    expect($hops)->not->toContain('msg.committed');
    expect($hops)->not->toContain('fanout.socket');
    expect($hops)->not->toContain('fanout.push.queued');
});
