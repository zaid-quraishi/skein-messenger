<?php

declare(strict_types=1);

use App\Jobs\FanOutMessage;
use App\Jobs\SendPushNotification;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;
use Illuminate\Support\Str;
use Tests\Support\Scheduling;

/**
 * Everything a send would have moved, in one value.
 *
 * @return array<string, mixed>
 */
function parkState(int $cid, int $userId): array
{
    return [
        'conversation' => (array) DB::table('conversations')->where('id', $cid)
            ->select('last_seq', 'last_rev', 'last_message_at', 'last_message_preview', 'last_message_sender_id')
            ->first(),
        'watermarks' => (array) DB::table('participants')
            ->where(['conversation_id' => $cid, 'user_id' => $userId])
            ->select('last_read_seq', 'last_read_at', 'last_delivered_seq', 'last_delivered_at')
            ->first(),
        'messages' => DB::table('messages')->where('conversation_id', $cid)->count(),
    ];
}

it('parks without moving a counter, a chat-list field or a watermark', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $me, 'cid' => $cid] = pair();

    send($ravi, $cid, 'an ordinary send first')->assertCreated();

    $before = parkState($cid, $me);
    $badgeBefore = (int) delta($asha)['badge'];
    $ashaUnreadBefore = (int) conversationIn(delta($asha), $cid)['unread_count'];

    $recorder = recordBroadcasts();
    Queue::fake([FanOutMessage::class, SendPushNotification::class]);

    $body = Scheduling::park($ravi, $cid, 'for tomorrow morning', Scheduling::at(3600))
        ->assertStatus(202)
        ->json();

    expect($body)->toHaveKeys(['client_id', 'scheduled_at', 'conversation_id'])
        // A parked row has no message_id, no seq and no rev, and filling those with zeroes
        // would put a zero into the ordering authority itself.
        ->and($body)->not->toHaveKey('seq')
        ->and($body)->not->toHaveKey('message_id')
        ->and($body['conversation_id'])->toBe($cid);

    expect(parkState($cid, $me))->toBe($before)
        ->and(DB::table('scheduled_messages')->count())->toBe(1);

    Queue::assertNotPushed(FanOutMessage::class);
    Queue::assertNotPushed(SendPushNotification::class);

    expect($recorder->sent)->toBe([])
        ->and((int) delta($asha)['badge'])->toBe($badgeBefore)
        ->and((int) conversationIn(delta($asha), $cid)['unread_count'])->toBe($ashaUnreadBefore);
});

it('bounds scheduled_at at the promoter resolution and at the horizon', function (int $offsetSeconds, int $status) {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $response = Scheduling::park($ravi, $cid, 'bounded', Scheduling::at($offsetSeconds))->assertStatus($status);

    if ($status === 422) {
        $response->assertJsonPath('error.code', 'validation_failed');
        expect(DB::table('scheduled_messages')->count())->toBe(0);
    } else {
        expect(DB::table('scheduled_messages')->count())->toBe(1);
    }

    expect(DB::table('messages')->where('conversation_id', $cid)->count())->toBe(0);
})->with([
    'a second in the past' => [-1, 422],
    'this very instant' => [0, 422],
    'thirty seconds out, under the floor' => [30, 422],
    'a day past the horizon' => [366 * 86400, 422],
    'sixty-one seconds out' => [61, 202],
]);

it('applies every other send validation at park time and creates nothing when it fails', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    // Another conversation, so a parent can name a message that is not in this one.
    ['token' => $mira, 'user' => $miraUser] = signIn('mira@example.com', 'mira');
    $other = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $miraUser->id])->json('conversation.id');
    $foreignParent = (int) send($ravi, $other, 'elsewhere')->assertCreated()->json('d.message_id');

    $at = Scheduling::at(3600);

    Scheduling::park($ravi, $cid, '   ', $at)->assertStatus(422);
    Scheduling::park($ravi, $cid, str_repeat('a', 4097), $at)->assertStatus(422);
    Scheduling::park($ravi, $cid, 'quoting the wrong chat', $at, d: ['parent_message_id' => $foreignParent])
        ->assertStatus(422)
        ->assertJsonPath('error.fields.parent_message_id', ['not_in_conversation']);

    foreach (['media', 'voice'] as $type) {
        Scheduling::park($ravi, $cid, 'not this phase', $at, d: ['type' => $type])
            ->assertStatus(422)
            ->assertJsonPath('error.code', 'validation_failed');
    }

    expect(DB::table('scheduled_messages')->count())->toBe(0);

    ['token' => $stranger] = signIn('stranger@example.com', 'stranger');

    $notMine = Scheduling::park($stranger, $cid, 'not mine', $at)->assertNotFound()->json();
    $nothing = Scheduling::park($stranger, 999_999, 'nowhere', $at)->assertNotFound()->json();

    expect($nothing)->toBe($notMine)
        ->and(DB::table('scheduled_messages')->count())->toBe(0);

    // A scheduled REPLY inside the conversation is an ordinary reply and parks.
    $parent = (int) send($asha, $cid, 'quote me')->assertCreated()->json('d.message_id');

    Scheduling::park($ravi, $cid, 'replying tomorrow', $at, d: ['parent_message_id' => $parent])
        ->assertStatus(202);

    expect((int) DB::table('scheduled_messages')->value('parent_message_id'))->toBe($parent);
});

it('resolves a re-submitted identical park to one row and a 200', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $clientId = (string) Str::uuid();
    $at = Scheduling::at(3600);

    $first = Scheduling::park($ravi, $cid, 'once', $at, $clientId)->assertStatus(202)->json();
    $second = Scheduling::park($ravi, $cid, 'once', $at, $clientId)->assertStatus(200)->json();

    // Byte-identical bodies: the 202/200 split is the only difference, mirroring the send's
    // 201/200 split.
    expect($second)->toBe($first)
        ->and(DB::table('scheduled_messages')->count())->toBe(1)
        ->and(DB::table('messages')->where('conversation_id', $cid)->count())->toBe(0);
});

it('keeps a parked message private to its sender', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    Scheduling::park($ravi, $cid, 'a secret for tomorrow', Scheduling::at(3600))->assertStatus(202);

    // Asha's every read of the conversation.
    $hers = json_encode([
        'delta' => delta($asha),
        'sync' => sync($asha, [$cid => 0]),
        'scheduled' => test()->withToken($asha)->getJson("/api/v1/conversations/{$cid}/scheduled")
            ->assertOk()->json(),
    ], JSON_THROW_ON_ERROR);

    expect($hers)->not->toContain('a secret for tomorrow');

    // Her own scheduled list for the shared conversation is empty -- the list is scoped
    // `sender_id = :me`, not merely filtered afterwards.
    expect(test()->withToken($asha)->getJson("/api/v1/conversations/{$cid}/scheduled")->json('scheduled'))
        ->toBe([]);

    // Ravi's own list names it exactly once.
    $mine = test()->withToken($ravi)->getJson("/api/v1/conversations/{$cid}/scheduled")->assertOk()->json('scheduled');

    expect($mine)->toHaveCount(1)
        ->and($mine[0]['body'])->toBe('a secret for tomorrow')
        ->and($mine[0])->toHaveKeys(['client_id', 'body', 'scheduled_at', 'parent_message_id']);

    // And a list for a conversation the caller is not in is refused indistinguishably from one
    // that does not exist.
    ['token' => $stranger] = signIn('stranger@example.com', 'stranger');

    $notMine = test()->withToken($stranger)->getJson("/api/v1/conversations/{$cid}/scheduled")
        ->assertNotFound()->json();
    $nothing = test()->withToken($stranger)->getJson('/api/v1/conversations/999999/scheduled')
        ->assertNotFound()->json();

    expect($nothing)->toBe($notMine);
});
