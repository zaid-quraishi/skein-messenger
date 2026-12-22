<?php

declare(strict_types=1);

use App\Data\SendMessageData;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;
use Tests\Support\Media;
use Tests\Support\Scheduling;

/** A media send whose `d` carries `album_id`, passed through untouched (null included). */
function albumMediaSend(string $token, int $cid, int $uploaderId, mixed $albumId, ?string $clientId = null): TestResponse
{
    $attachment = Media::attachment($uploaderId);

    return Media::send($token, $cid, (int) $attachment->id, d: ['album_id' => $albumId], clientId: $clientId);
}

/** A text send whose `d` carries `album_id`: the server does not check the type. */
function albumTextSend(string $token, int $cid, string $body, mixed $albumId): TestResponse
{
    return send($token, $cid, $body, extra: ['d' => ['type' => 'text', 'body' => $body, 'album_id' => $albumId]]);
}

/** The message rows of one conversation in a `/sync` read, keyed by server id. */
function albumSyncRows(string $token, int $cid): array
{
    $rows = [];

    foreach (batchFor(sync($token), $cid)['messages'] as $row) {
        $rows[(int) $row['id']] = $row;
    }

    return $rows;
}

it('accepts an album id on each media send, stores it, and echoes it in the ack and its replay', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $album = (string) Str::uuid();
    $clientId = (string) Str::uuid();

    $first = albumMediaSend($ravi, $cid, $raviId, $album, $clientId)->assertCreated();
    $second = albumMediaSend($ravi, $cid, $raviId, $album)->assertCreated();

    expect($first->json('d.album_id'))->toBe($album)
        ->and($second->json('d.album_id'))->toBe($album)
        // The ack's key order: the five identifiers, then the album id, then the attachment
        // the server derived from the bytes.
        ->and(array_keys($first->json('d')))
        ->toBe(['client_id', 'message_id', 'seq', 'rev', 'created_at', 'album_id', 'attachment'])
        ->and(DB::table('messages')->where('album_id', $album)->count())->toBe(2);

    // A retry of the accepted send: the 200 replay is byte-identical to the 201.
    $replay = Media::send($ravi, $cid, 999999, d: ['album_id' => $album], clientId: $clientId)->assertOk();

    expect($replay->json())->toBe($first->json());
});

it('echoes an upper-case album id in the canonical lower-case form every reader sees', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $album = (string) Str::uuid();

    $ack = albumTextSend($ravi, $cid, 'shouting', strtoupper($album))->assertCreated();

    expect($ack->json('d.album_id'))->toBe($album)
        ->and(albumSyncRows($asha, $cid)[(int) $ack->json('d.message_id')]['album_id'])->toBe($album);
});

it('accepts the album id beside client_id at the top level of the envelope too', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $album = (string) Str::uuid();

    $response = send($ravi, $cid, 'top level', extra: ['album_id' => $album])->assertCreated();

    expect($response->json('d.album_id'))->toBe($album);
});

it('carries the album id on the msg.new frame', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $recorder = recordBroadcasts();
    $album = (string) Str::uuid();

    albumMediaSend($ravi, $cid, $raviId, $album)->assertCreated();
    send($ravi, $cid, 'no album')->assertCreated();

    $frames = array_values(array_filter($recorder->sent, fn (array $sent) => $sent['event'] === 'msg.new'));

    expect($frames)->toHaveCount(2)
        ->and($frames[0]['payload']['d']['album_id'])->toBe($album)
        // Present and null, never absent: a column of the message, like `parent_message_id`
        // beside it.
        ->and($frames[1]['payload']['d'])->toHaveKey('album_id')
        ->and($frames[1]['payload']['d']['album_id'])->toBeNull();
});

it('carries the album id on the recipient\'s /sync read, directly after parent_message_id', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $album = (string) Str::uuid();

    $a = (int) albumMediaSend($ravi, $cid, $raviId, $album)->assertCreated()->json('d.message_id');
    $b = (int) albumMediaSend($ravi, $cid, $raviId, $album)->assertCreated()->json('d.message_id');
    $plain = (int) send($ravi, $cid, 'after the album')->assertCreated()->json('d.message_id');

    $rows = albumSyncRows($asha, $cid);

    expect($rows[$a]['album_id'])->toBe($album)
        ->and($rows[$b]['album_id'])->toBe($album)
        ->and($rows[$plain])->toHaveKey('album_id')
        ->and($rows[$plain]['album_id'])->toBeNull();

    $keys = array_keys($rows[$plain]);

    expect(array_slice($keys, array_search('parent_message_id', $keys, true), 2))
        ->toBe(['parent_message_id', 'album_id']);
});

it('carries the album id on search results and on the starred list', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $album = (string) Str::uuid();
    $term = 'zqw'.Str::lower(Str::random(12));

    // A text send with an album id: the server does not check the type.
    $id = (int) albumTextSend($ravi, $cid, "album {$term}", $album)->assertCreated()->json('d.message_id');
    star($ravi, $id)->assertNoContent();

    expect(searchApi($ravi, $term)->assertOk()->json('results.0.message.album_id'))->toBe($album)
        ->and(starredApi($ravi)->assertOk()->json('results.0.message.album_id'))->toBe($album);
});

it('accepts an explicit null and an absent album id, and echoes null for both', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $explicit = albumMediaSend($ravi, $cid, $raviId, null)->assertCreated();
    $absent = send($ravi, $cid, 'no key at all')->assertCreated();

    expect($explicit->json('d'))->toHaveKey('album_id')
        ->and($explicit->json('d.album_id'))->toBeNull()
        ->and($absent->json('d'))->toHaveKey('album_id')
        ->and($absent->json('d.album_id'))->toBeNull()
        ->and(array_keys($absent->json('d')))
        ->toBe(['client_id', 'message_id', 'seq', 'rev', 'created_at', 'album_id']);

    $rows = albumSyncRows($asha, $cid);

    expect($rows[(int) $explicit->json('d.message_id')]['album_id'])->toBeNull()
        ->and($rows[(int) $absent->json('d.message_id')]['album_id'])->toBeNull();
});

it('refuses a malformed album id with 422 and allocates nothing', function (mixed $bad) {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $before = DB::table('conversations')->where('id', $cid)->value('last_seq');

    albumMediaSend($ravi, $cid, $raviId, $bad)
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonStructure(['error' => ['fields' => ['album_id']]]);

    expect(DB::table('messages')->where('conversation_id', $cid)->count())->toBe(0)
        ->and(DB::table('conversations')->where('id', $cid)->value('last_seq'))->toBe($before);
})->with([
    'not a uuid' => 'album-one',
    'uuid without hyphens' => str_replace('-', '', '0b6f3c1e-9d7a-4c2b-8e1f-5a4d3c2b1a09'),
    'braced uuid' => '{0b6f3c1e-9d7a-4c2b-8e1f-5a4d3c2b1a09}',
    'truncated uuid' => '0b6f3c1e-9d7a-4c2b-8e1f-5a4d3c2b1a0',
    'an integer' => 42,
    'a boolean' => true,
    'an array' => [['0b6f3c1e-9d7a-4c2b-8e1f-5a4d3c2b1a09']],
]);

it('refuses a malformed top-level album id too', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    send($ravi, $cid, 'bad', extra: ['album_id' => 'nope'])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');
});

it('keeps the album id through an edit and through a delete', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $album = (string) Str::uuid();

    // A captioned photo of the album, whose caption is then edited.
    $edited = (int) Media::send($ravi, $cid, (int) Media::attachment($raviId)->id, d: [
        'body' => 'before the edit', 'album_id' => $album,
    ])->assertCreated()->json('d.message_id');
    $deleted = (int) albumTextSend($ravi, $cid, 'about to go', $album)->assertCreated()->json('d.message_id');

    test()->withToken($ravi)->patchJson("/api/v1/messages/{$edited}", ['d' => ['body' => 'after the edit']])->assertOk();
    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$deleted}")->assertOk();

    $rows = albumSyncRows($asha, $cid);

    expect($rows[$edited]['body'])->toBe('after the edit')
        ->and($rows[$edited]['album_id'])->toBe($album)
        // A tombstone as today: the body is gone, the row's own columns stay.
        ->and($rows[$deleted]['deleted_at'])->not->toBeNull()
        ->and($rows[$deleted]['album_id'])->toBe($album);
});

it('promotes a scheduled send with a null album id', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    Scheduling::park($ravi, $cid, 'later', Scheduling::at(120))->assertStatus(202);
    Scheduling::makeDue();
    Scheduling::promote();

    $row = array_values(array_filter(albumSyncRows($asha, $cid), fn (array $r) => $r['body'] === 'later'))[0];

    expect($row['body'])->toBe('later')
        ->and($row)->toHaveKey('album_id')
        ->and($row['album_id'])->toBeNull()
        ->and(SendMessageData::fromScheduled((object) [
            'conversation_id' => $cid, 'sender_id' => 1, 'sender_device_id' => null,
            'client_id' => (string) Str::uuid(), 'type' => 'text', 'body' => 'x', 'parent_message_id' => null,
        ])->albumId)->toBeNull();
});

it('adds a nullable uuid column with no index, and runs down and up again', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $album = (string) Str::uuid();
    $id = (int) albumTextSend($ravi, $cid, 'from before', $album)->assertCreated()->json('d.message_id');

    $column = fn () => DB::selectOne(<<<'SQL'
        SELECT data_type, is_nullable, column_default FROM information_schema.columns
         WHERE table_name = 'messages' AND column_name = 'album_id'
    SQL);

    expect($column()->data_type)->toBe('uuid')
        ->and($column()->is_nullable)->toBe('YES')
        ->and($column()->column_default)->toBeNull()
        ->and((int) DB::scalar("SELECT count(*) FROM pg_indexes WHERE tablename = 'messages' AND indexdef LIKE '%album_id%'"))->toBe(0);

    $migration = require database_path('migrations/2026_09_25_100000_add_album_id_to_messages.php');

    $migration->down();

    expect($column())->toBeNull();

    $migration->up();

    // A row that existed before the column reads null: the pre-migration state.
    expect($column()->data_type)->toBe('uuid')
        ->and(DB::table('messages')->where('id', $id)->value('album_id'))->toBeNull()
        ->and(albumSyncRows($asha, $cid)[$id]['album_id'])->toBeNull();
});
