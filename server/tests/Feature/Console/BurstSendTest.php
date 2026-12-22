<?php

declare(strict_types=1);

use App\Console\Commands\BurstSend;
use App\Models\Conversation;
use App\Models\Message;
use App\Models\User;
use Illuminate\Support\Facades\Artisan;

/*
 * skein:burst-send
 *
 * Exercised in-process here. The command's real job is to be spawned as N separate OS
 * processes by tests/Concurrency/SeqIntegrityTest.php -- these assertions only prove the
 * single-process contract that suite depends on: deterministic client_ids, contiguous seq, and
 * a parseable ack line.
 */

it('sends n messages through the real action and prints one parseable ack per message', function () {
    $a = User::factory()->create();
    $b = User::factory()->create();
    $conversation = Conversation::factory()->direct($a, $b)->create();

    $exit = Artisan::call('skein:burst-send', [
        '--conversation' => $conversation->id,
        '--sender' => $a->id,
        '--count' => 25,
        '--client-id-prefix' => 'fixture',
    ]);

    expect($exit)->toBe(0);

    $lines = array_values(array_filter(explode("\n", str_replace("\r", '', Artisan::output()))));

    expect($lines)->toHaveCount(25);

    foreach ($lines as $index => $line) {
        $parts = explode("\t", $line);
        expect($parts[0])->toBe('ACK');
        expect($parts)->toHaveCount(7);
        expect($parts[1])->toBe(BurstSend::clientId('fixture', $index + 1));
        expect((int) $parts[3])->toBe($index + 1);   // seq, contiguous from 1
        expect($parts[6])->toBe('0');                // not deduped
    }

    $conversation->refresh();
    expect((int) $conversation->last_seq)->toBe(25);
    expect(Message::query()->where('conversation_id', $conversation->id)->count())->toBe(25);
});

it('mints the same client_id for the same prefix and index in any process', function () {
    // This is the whole basis of the duplicate variant: eight processes replaying one set of
    // client_ids must agree on what those ids are without communicating.
    expect(BurstSend::clientId('shared', 7))->toBe(BurstSend::clientId('shared', 7));
    expect(BurstSend::clientId('shared', 7))->not->toBe(BurstSend::clientId('shared', 8));
    expect(BurstSend::clientId('shared', 7))->not->toBe(BurstSend::clientId('other', 7));
    expect(BurstSend::clientId('shared', 7))->toMatch('/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-8[0-9a-f]{3}-[0-9a-f]{12}$/');
});

it('replays as a dedupe hit rather than a second insert when the same prefix is sent twice', function () {
    $a = User::factory()->create();
    $b = User::factory()->create();
    $conversation = Conversation::factory()->direct($a, $b)->create();

    $args = [
        '--conversation' => $conversation->id,
        '--sender' => $a->id,
        '--count' => 10,
        '--client-id-prefix' => 'replay',
    ];

    Artisan::call('skein:burst-send', $args);
    $first = Artisan::output();

    Artisan::call('skein:burst-send', $args);
    $second = Artisan::output();

    expect(Message::query()->where('conversation_id', $conversation->id)->count())->toBe(10);

    $conversation->refresh();
    expect((int) $conversation->last_seq)->toBe(10);

    $strip = fn (string $out) => array_map(
        // Drop the trailing deduped flag; everything before it must be identical, which is the
        // "a dedupe hit returns the ORIGINAL ack" property.
        fn (string $l) => implode("\t", array_slice(explode("\t", $l), 0, 6)),
        array_values(array_filter(explode("\n", str_replace("\r", '', $out))))
    );

    expect($strip($second))->toBe($strip($first));

    foreach ($strip($second) as $i => $_) {
        expect(explode("\t", array_values(array_filter(explode("\n", str_replace("\r", '', $second))))[$i])[6])->toBe('1');
    }
});

it('reports a non-participant sender as a failure without inventing a seq', function () {
    $a = User::factory()->create();
    $b = User::factory()->create();
    $outsider = User::factory()->create();
    $conversation = Conversation::factory()->direct($a, $b)->create();

    $exit = Artisan::call('skein:burst-send', [
        '--conversation' => $conversation->id,
        '--sender' => $outsider->id,
        '--count' => 3,
    ]);

    expect($exit)->not->toBe(0);
    expect(Artisan::output())->toContain('not_found');

    $conversation->refresh();
    expect((int) $conversation->last_seq)->toBe(0);
});
