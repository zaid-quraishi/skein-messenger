<?php

declare(strict_types=1);

use App\Jobs\FanOutMessage;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

/*
 * The text wire did not move
 *
 * The no-regression property the whole change rests on.
 */

/**
 * Captured from the pre-extraction FanOutMessage::handle() and FetchMessageDelta::batch().
 */
const PHASE_1_TEXT_ROW = '{"id":{id},"client_id":"11111111-2222-3333-4444-555555555555",'
    .'"sender_id":{sender},"sender_device_id":{device},"seq":1,"rev":1,'
    .'"type":"text","body":"hello world","created_at":"{created_at}",'
    .'"edited_at":null,"deleted_at":null}';

function originalTextRow(): string
{
    return substr(PHASE_1_TEXT_ROW, 0, -1).',"parent_message_id":null}';
}

function currentTextRow(): string
{
    return substr(originalTextRow(), 0, -1).',"album_id":null}';
}

it('emits a byte-identical text row on msg new and in a sync batch', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $recorder = recordBroadcasts();

    $clientId = '11111111-2222-3333-4444-555555555555';
    send($ravi, $cid, 'hello world', clientId: $clientId)->assertCreated();

    $message = DB::table('messages')->where('client_id', $clientId)->first();

    $recorder->sent = [];
    (new FanOutMessage((int) $message->id, $cid))->handle();

    $frame = collect($recorder->sent)->firstWhere('event', 'msg.new')['payload']['d'];
    $row = collect(batchFor(sync($ravi, [$cid => 0]), $cid)['messages'])->firstWhere('client_id', $clientId);

    $expected = Str::swap([
        '{id}' => (string) (int) $message->id,
        '{sender}' => (string) (int) $message->sender_id,
        '{device}' => (string) (int) $message->sender_device_id,
        '{created_at}' => $row['created_at'],
    ], currentTextRow());

    expect(json_encode($frame, JSON_THROW_ON_ERROR))->toBe($expected);
    expect(json_encode($row, JSON_THROW_ON_ERROR))->toBe($expected);
});

it('keeps the original keys in their original order and adds only the parent and the album id', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $clientId = (string) Str::uuid();
    send($ravi, $cid, 'hello world', clientId: $clientId)->assertCreated();

    $row = collect(batchFor(sync($ravi, [$cid => 0]), $cid)['messages'])->firstWhere('client_id', $clientId);

    expect(array_keys($row))->toBe([
        'id', 'client_id', 'sender_id', 'sender_device_id', 'seq', 'rev',
        'type', 'body', 'created_at', 'edited_at', 'deleted_at',
        'parent_message_id', 'album_id',
    ]);

    // Present and NULL, never omitted: a column of the message, carried as the column is,
    // exactly as `edited_at` and `deleted_at` are.
    expect($row)->toHaveKey('parent_message_id');
    expect($row['parent_message_id'])->toBeNull();

    // And no empty array under a key an unreacted message must not carry.
    expect($row)->not->toHaveKey('reactions');
});

it('leaves a system row unattributed and attachment-free', function () {
    ['ravi' => $ravi] = pair();

    $groupId = (int) createGroup($ravi, [], 'Sunday football')->assertCreated()->json('conversation.id');

    $row = collect(batchFor(sync($ravi, [$groupId => 0]), $groupId)['messages'])
        ->firstWhere('type', 'system');

    expect($row)->not->toBeNull();
    expect($row['sender_id'])->toBeNull();
    expect($row['sender_device_id'])->toBeNull();
    expect($row['client_id'])->toBeNull();
    expect($row)->not->toHaveKey('attachment');

    // A system row carries the twelfth key too.
    expect($row)->toHaveKey('parent_message_id');
    expect($row['parent_message_id'])->toBeNull();
});
