<?php

declare(strict_types=1);

use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;

/* The wire says milliseconds, so storage must too. */

/** The three numbers that disagreed. */
function epochMs(string $table, string $column, int $id): array
{
    $row = DB::selectOne(<<<SQL
        SELECT floor(extract(epoch from {$column}) * 1000)::bigint AS floor_ms,
               round(extract(epoch from {$column}) * 1000)::bigint AS round_ms,
               (extract(epoch from {$column}) * 1000)::bigint      AS harness_ms
          FROM {$table} WHERE id = :id
    SQL, ['id' => $id]);

    return [
        'floor' => (int) $row->floor_ms,
        'round' => (int) $row->round_ms,
        'harness' => (int) $row->harness_ms,
    ];
}

function wireMs(?string $iso): int
{
    return (int) CarbonImmutable::parse((string) $iso)->getPreciseTimestamp(3);
}

it('stores created_at on a millisecond boundary, so the ack and the harness projection agree', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $ack = send($ravi, $cid, 'hey')->assertStatus(201)->json('d');

    $stored = epochMs('messages', 'created_at', (int) $ack['message_id']);

    // Nothing past the millisecond survived the insert...
    expect($stored['floor'])->toBe($stored['round'])
        // ...so truncating (the wire) and rounding are one number.
        ->and($stored['harness'])->toBe($stored['floor'])
        ->and(wireMs($ack['created_at']))->toBe($stored['harness']);
});

it('keeps last_message_at bit-identical to created_at at the reduced precision', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->assertStatus(201)->json('d.message_id');

    $conversation = epochMs('conversations', 'last_message_at', $cid);

    // Both columns are written from the same `now()`; narrowing one without the other would
    // have split them for exactly the sub-millisecond values this guards against.
    expect($conversation['floor'])->toBe($conversation['round'])
        ->and($conversation['harness'])->toBe(epochMs('messages', 'created_at', $id)['harness']);
});

it('stores edited_at and deleted_at on a millisecond boundary too', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $edited = (int) send($ravi, $cid, 'hey')->json('d.message_id');
    $deleted = (int) send($ravi, $cid, 'doomed')->json('d.message_id');

    $editAck = $this->withToken($ravi)
        ->patchJson("/api/v1/messages/{$edited}", ['d' => ['body' => 'hey!']])
        ->assertOk()->json('d');

    $deleteAck = $this->withToken($ravi)
        ->deleteJson("/api/v1/messages/{$deleted}")
        ->assertOk()->json('d');

    $storedEdit = epochMs('messages', 'edited_at', $edited);
    $storedDelete = epochMs('messages', 'deleted_at', $deleted);

    expect($storedEdit['floor'])->toBe($storedEdit['round'])
        ->and(wireMs($editAck['edited_at']))->toBe($storedEdit['harness'])
        ->and($storedDelete['floor'])->toBe($storedDelete['round'])
        ->and(wireMs($deleteAck['deleted_at']))->toBe($storedDelete['harness']);
});

it('delivers the same millisecond through sync as through the ack', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $ack = send($ravi, $cid, 'hey')->assertStatus(201)->json('d');

    // Inlined rather than reusing SyncTest's helper: a function declared in a test file is
    // only visible to files loaded into the same process, which is an arbitrary subset under
    // --parallel.
    $payload = $this->withToken($asha)->postJson('/api/v1/sync', [
        'v' => 1,
        't' => 'sync.request',
        'd' => ['cursors' => [['cid' => $cid, 'since_rev' => 0]]],
    ])->assertOk()->json();

    $message = null;

    foreach ($payload['d']['batches'] as $batch) {
        if ($batch['cid'] === $cid) {
            $message = $batch['messages'][0];
        }
    }

    expect($message)->not->toBeNull()
        ->and(wireMs($message['created_at']))->toBe(wireMs($ack['created_at']))
        ->and(wireMs($message['created_at']))
        ->toBe(epochMs('messages', 'created_at', (int) $ack['message_id'])['harness']);
});

/*
 * The regression itself, stated as a fact about the schema rather than about a row: a fresh
 * `timestamptz` column would let a sub-millisecond value back in and reopen the 834/835 diff,
 * and no amount of green assertions above would catch it on a run where the clock happened to
 * land below .5.
 */
it('declares the wire-carried timestamp columns at millisecond precision', function () {
    $columns = DB::select(<<<'SQL'
        SELECT table_name, column_name, datetime_precision
          FROM information_schema.columns
         WHERE (table_name = 'messages'      AND column_name IN ('created_at','edited_at','deleted_at'))
            OR (table_name = 'conversations' AND column_name = 'last_message_at')
         ORDER BY table_name, column_name
    SQL);

    expect($columns)->toHaveCount(4);

    foreach ($columns as $column) {
        expect((int) $column->datetime_precision)
            ->toBe(3, "{$column->table_name}.{$column->column_name} must be timestamptz(3)");
    }
});
