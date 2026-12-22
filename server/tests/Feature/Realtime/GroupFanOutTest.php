<?php

declare(strict_types=1);

use App\Actions\Messaging\CreateSystemMessage;
use App\Jobs\SendPushNotification;
use App\Models\Conversation;
use App\Models\Device;
use App\Models\User;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;

/**
 * A signed-in creator sitting in a group of `$size` current participants.
 *
 * @return array{token: string, cid: int, creator: User, members: list<int>}
 */
function groupOf(int $size, string $email = 'ravi@example.com', string $username = 'ravi_k'): array
{
    ['token' => $token, 'user' => $creator] = signIn($email, $username);

    $conversation = Conversation::factory()
        ->group($creator)
        ->withMembers(max($size - 1, 0))
        ->create();

    $cid = (int) $conversation->id;

    return [
        'token' => $token,
        'cid' => $cid,
        'creator' => $creator,
        'members' => DB::table('participants')->where('conversation_id', $cid)
            ->whereNull('left_at')->pluck('user_id')
            ->map(fn ($id) => (int) $id)->all(),
    ];
}

it('publishes a 250-member group in three calls with every channel exactly once', function () {
    ['token' => $token, 'cid' => $cid, 'members' => $members] = groupOf(250);

    expect($members)->toHaveCount(250);

    $recorder = recordBroadcasts();

    send($token, $cid, 'hey')->assertStatus(201);

    // 250 channels at 100 per publish. The Pusher protocol rejects the 101st channel of a
    // single trigger outright, so this is five calls at N = 500 and three here -- to a service
    // on the same box.
    expect($recorder->sent)->toHaveCount(3)
        ->and(array_map(fn (array $call) => count($call['channels']), $recorder->sent))->toBe([100, 100, 50]);

    $channels = array_merge(...array_column($recorder->sent, 'channels'));

    // Every participant addressed, exactly once, across the chunks -- the property a silent
    // truncation or an off-by-one chunk would break.
    expect($channels)->toHaveCount(250)
        ->and(array_unique($channels))->toHaveCount(250)
        ->and($channels)->toEqualCanonicalizing(
            array_map(fn (int $id) => 'private-user.'.$id, $members),
        );

    foreach ($recorder->sent as $call) {
        expect($call['event'])->toBe('msg.new')
            ->and($call['payload']['d']['body'])->toBe('hey');
    }
});

it('excludes a departed participant from the channels and from the push decision', function () {
    ['token' => $token, 'cid' => $cid, 'members' => $members] = groupOf(5);

    $departed = $members[4];
    $device = Device::factory()->for(User::query()->findOrFail($departed))->create();

    DB::update(
        'UPDATE participants SET left_at = now() WHERE conversation_id = :cid AND user_id = :uid',
        ['cid' => $cid, 'uid' => $departed],
    );

    $recorder = recordBroadcasts();
    Queue::fake([SendPushNotification::class]);

    send($token, $cid, 'hey')->assertStatus(201);

    $channels = array_merge(...array_column($recorder->sent, 'channels'));

    expect($channels)->toHaveCount(4)
        ->and($channels)->not->toContain('private-user.'.$departed);

    // The same single participant read drives the socket channels and scopes the device query,
    // so a departed member cannot be missed by one and served by the other.
    Queue::assertNotPushed(SendPushNotification::class,
        fn (SendPushNotification $job) => $job->deviceId === (int) $device->id);
});

it('consumes one seq and writes one row whatever the group size', function () {
    foreach ([[2, 'ravi@example.com', 'ravi_k'], [400, 'asha@example.com', 'asha']] as [$size, $email, $username]) {
        ['token' => $token, 'cid' => $cid, 'creator' => $creator] = groupOf($size, $email, $username);

        $before = (int) DB::table('conversations')->where('id', $cid)->value('last_seq');
        $others = DB::table('participants')->where('conversation_id', $cid)
            ->where('user_id', '<>', $creator->id)
            ->orderBy('user_id')->get()->toArray();

        recordBroadcasts();

        send($token, $cid, 'hey')->assertStatus(201);

        expect((int) DB::table('conversations')->where('id', $cid)->value('last_seq'))->toBe($before + 1)
            ->and(DB::table('messages')->where('conversation_id', $cid)->where('seq', $before + 1)->count())->toBe(1);

        // Nothing per recipient: no per-message state store exists, and a send touches no
        // participant row but the sender's own. That is what makes the send O(1) in N and the
        // receipts derived rather than recorded.
        expect(DB::table('participants')->where('conversation_id', $cid)
            ->where('user_id', '<>', $creator->id)
            ->orderBy('user_id')->get()->toArray())->toEqual($others);
    }
});

it('broadcasts a system message on the socket and enqueues no push for anyone', function () {
    ['cid' => $cid, 'creator' => $creator, 'members' => $members] = groupOf(4);

    // Every member holds a token and no live socket -- the exact shape that would otherwise be
    // woken.
    foreach ($members as $userId) {
        Device::factory()->for(User::query()->findOrFail($userId))->create();
    }

    $recorder = recordBroadcasts();
    Queue::fake([SendPushNotification::class]);

    app(CreateSystemMessage::class)->handle($cid, SystemEvent::memberAdded((int) $creator->id, $members[1]));

    // The socket broadcast still happens: it is cheap and keeps live clients current, and a
    // connected member must render the event inline immediately.
    $byEvent = fn (string $name) => array_values(array_filter(
        $recorder->sent,
        fn (array $sent) => ltrim((string) $sent['event'], '.') === $name,
    ));

    expect($byEvent('msg.new'))->toHaveCount(1)
        ->and($byEvent('msg.new')[0]['payload']['d']['type'])->toBe('system')
        ->and($byEvent('msg.new')[0]['payload']['d']['sender_id'])->toBeNull()
        ->and($byEvent('msg.new')[0]['channels'])->toHaveCount(4);

    expect($byEvent('read.update'))->toHaveCount(1)
        ->and($byEvent('read.update')[0]['payload']['d']['user_id'])->toBe((int) $creator->id)
        ->and($recorder->sent)->toHaveCount(2);

    // The push decision is skipped entirely. Not a job that no-ops -- no job.
    Queue::assertNothingPushed();
});

it('wakes every eligible device for the text message that follows', function () {
    ['token' => $token, 'cid' => $cid, 'creator' => $creator, 'members' => $members] = groupOf(4);

    // Recipients only. The creator keeps the single device signIn() gave them, which is the
    // SENDING device and is excluded on its own grounds.
    $devices = [];
    foreach ($members as $userId) {
        if ($userId !== (int) $creator->id) {
            $devices[$userId] = (int) Device::factory()->for(User::query()->findOrFail($userId))->create()->id;
        }
    }

    recordBroadcasts();
    Queue::fake([SendPushNotification::class]);

    app(CreateSystemMessage::class)->handle($cid, SystemEvent::memberAdded((int) $creator->id, $members[1]));
    Queue::assertNothingPushed();

    send($token, $cid, 'and we are on for Sunday')->assertStatus(201);

    // The exclusion is scoped to the `system` type and alters targeting for nothing else: the
    // very devices that were not woken a moment ago all wake for the text message, exactly
    // once each.
    foreach ($devices as $deviceId) {
        expect(Queue::pushed(SendPushNotification::class,
            fn (SendPushNotification $job) => $job->deviceId === $deviceId)->count())->toBe(1);
    }

    expect(Queue::pushed(SendPushNotification::class))->toHaveCount(count($devices));
});

it('carries no message content into the push, so a system message cannot contribute a line', function () {
    ['token' => $token, 'cid' => $cid, 'creator' => $creator, 'members' => $members] = groupOf(3);

    Device::factory()->for(User::query()->findOrFail($members[1]))->create();

    recordBroadcasts();

    // Faked BEFORE the sends. The push job runs synchronously here, and an unfaked Firebase
    // client raises an unclassified error that the job treats as a dead token and CLEARS --
    // silently disarming the fixture for anything asserted afterwards.
    $sent = fakeMessaging();

    app(CreateSystemMessage::class)->handle($cid, SystemEvent::titleChanged((int) $creator->id, 'Sunday football XI'));

    // Not merely no job: nothing reached FCM either.
    expect($sent)->toHaveCount(0);

    send($token, $cid, 'kickoff at nine')->assertStatus(201);

    // The wake is content-free with one shared collapse key, so it says "sync now" and nothing
    // else. There is no field a system message could occupy, which is why "no line for the
    // system message" is structural on the server and the client builds every notification
    // from its own local store.
    expect($sent)->toHaveCount(1);

    $encoded = json_encode($sent[0], JSON_THROW_ON_ERROR);

    expect($encoded)->not->toContain('kickoff at nine')
        ->and($encoded)->not->toContain('Sunday football XI')
        ->and($encoded)->not->toContain('title_changed')
        ->and($encoded)->not->toContain('system')
        ->and($encoded)->toContain('"cid":"'.$cid.'"');
});
