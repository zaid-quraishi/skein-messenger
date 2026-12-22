<?php

declare(strict_types=1);

use App\Actions\Messaging\ReactMessage;
use App\Actions\Messaging\SendMessage;
use App\Data\SendMessageData;
use App\Jobs\SendPushNotification;
use App\Models\Conversation;
use App\Models\Device;
use App\Models\User;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;
use Illuminate\Support\Str;

/**
 * A signed-in author in a group of `$size`, holding one message that nobody has a device for
 * yet.
 *
 * Devices are created by the caller AFTER this returns, deliberately: the send inside it fans
 * out, and a participant holding an eligible device at that moment would be woken by the
 * MESSAGE, putting a push in the recorder that has nothing to do with any reaction.
 *
 * @return array{token: string, cid: int, author: User, message: int, others: list<int>}
 */
function reactionPushArena(int $size = 12): array
{
    ['token' => $token, 'user' => $author] = signIn('ravi@example.com', 'ravi_k');

    $conversation = Conversation::factory()->group($author)->withMembers($size - 1)->create();
    $cid = (int) $conversation->id;

    $message = (int) send($token, $cid, 'worth a heart')->assertStatus(201)->json('d.message_id');

    return [
        'token' => $token,
        'cid' => $cid,
        'author' => $author,
        'message' => $message,
        'others' => DB::table('participants')
            ->where('conversation_id', $cid)
            ->where('user_id', '<>', $author->id)
            ->orderBy('user_id')
            ->pluck('user_id')
            ->map(fn ($id) => (int) $id)
            ->all(),
    ];
}

/** One disconnected, token-holding device per user id. */
function reactionPushDevices(array $userIds): array
{
    $devices = [];

    foreach ($userIds as $userId) {
        $devices[$userId] = (int) Device::factory()->for(User::query()->findOrFail($userId))->create()->id;
    }

    return $devices;
}

it('wakes exactly the author disconnected token-holding device and nobody else in a group of twelve', function () {
    ['cid' => $cid, 'author' => $author, 'message' => $message, 'others' => $others] = reactionPushArena(12);

    expect($others)->toHaveCount(11);

    // Every one of the twelve holds a device that would be woken by an ordinary message: a
    // token, and no live socket. Eleven of them must get nothing.
    $devices = reactionPushDevices([(int) $author->id, ...$others]);

    // And the author holds a second device that is CONNECTED, plus the tokenless one
    // `signIn()` gave them -- so the single wake below is the intersection of three conditions
    // rather than "the author's devices".
    $live = (int) Device::factory()->for($author)->connected()->create()->id;

    Queue::fake([SendPushNotification::class]);

    app(ReactMessage::class)->set($message, $others[0], '❤️');

    Queue::assertPushed(SendPushNotification::class, 1);
    Queue::assertPushed(
        SendPushNotification::class,
        fn (SendPushNotification $job) => $job->deviceId === $devices[(int) $author->id]
            && $job->conversationId === $cid
            && $job->queue === 'push',
    );

    foreach ($others as $userId) {
        Queue::assertNotPushed(
            SendPushNotification::class,
            fn (SendPushNotification $job) => $job->deviceId === $devices[$userId],
        );
    }

    Queue::assertNotPushed(
        SendPushNotification::class,
        fn (SendPushNotification $job) => $job->deviceId === $live,
    );
});

it('wakes nobody on a clear', function () {
    ['author' => $author, 'message' => $message, 'others' => $others] = reactionPushArena(3);

    /*
     * The reaction to be withdrawn is set BEFORE anyone holds a device, for the same reason
     * `reactionPushArena()` sends its message before them: this set is fixture, not the
     * subject, and the queue is `sync` here with no fake installed yet, so an eligible device
     * at this moment would send the wake for real -- resolving the live Firebase client, which
     * reads a service account JSON that exists on no test machine and is in FCM's hands when
     * it does. Devices land between the set and the clear, which is exactly where this test
     * needs them: every participant holds one when the clear runs.
     */
    app(ReactMessage::class)->set($message, $others[0], '❤️');

    reactionPushDevices([(int) $author->id, ...$others]);

    Queue::fake([SendPushNotification::class]);

    app(ReactMessage::class)->clear($message, $others[0]);

    // Withdrawing a reaction is not news anyone needs delivered out of band, and a wake for it
    // would spend a recipient's battery on the absence of news. The author's connected devices
    // still observe the removal on their sockets.
    Queue::assertNothingPushed();
});

it('wakes nobody when the author reacts to their own message', function () {
    ['author' => $author, 'message' => $message, 'others' => $others] = reactionPushArena(3);

    $devices = reactionPushDevices([(int) $author->id, ...$others]);

    Queue::fake([SendPushNotification::class]);

    app(ReactMessage::class)->set($message, (int) $author->id, '👍');

    // The actor is excluded whole, so none of the actor's devices is ever considered -- which
    // is also why there is no `sender_device_id` skip on this path as there is on a message's.
    Queue::assertNothingPushed();
    expect($devices[(int) $author->id])->toBeInt();
});

/* The mute asymmetry -- scoped to the reaction wake and to nothing else */

it('enqueues no reaction wake for a muted author while an ordinary message still wakes them', function () {
    ['cid' => $cid, 'author' => $author, 'message' => $message, 'others' => $others] = reactionPushArena(3);

    $devices = reactionPushDevices([(int) $author->id, ...$others]);
    $authorDevice = $devices[(int) $author->id];

    DB::update(
        'UPDATE participants SET muted_until = :until WHERE conversation_id = :cid AND user_id = :uid',
        ['until' => now()->addDay()->toDateTimeString(), 'cid' => $cid, 'uid' => $author->id],
    );

    Queue::fake([SendPushNotification::class]);

    app(ReactMessage::class)->set($message, $others[0], '❤️');

    Queue::assertNothingPushed();

    /*
     * The other half, and the reason this asymmetry must not be "made consistent" in either
     * direction: a MESSAGE wake serves convergence as well as notification, so suppressing it
     * server-side would leave a muted conversation un-synced until the next foreground. Mute
     * for a message is applied client-side, in `AndroidNotifier.postFor`.
     */
    app(SendMessage::class)->handle(new SendMessageData(
        conversationId: $cid,
        senderId: $others[0],
        senderDeviceId: null,
        clientId: (string) Str::uuid(),
        type: 'text',
        body: 'an ordinary message in the same muted conversation',
    ));

    Queue::assertPushed(
        SendPushNotification::class,
        fn (SendPushNotification $job) => $job->deviceId === $authorDevice && $job->conversationId === $cid,
    );
});

it('wakes an author whose mute has expired', function () {
    ['cid' => $cid, 'author' => $author, 'message' => $message, 'others' => $others] = reactionPushArena(3);

    $devices = reactionPushDevices([(int) $author->id, ...$others]);

    // A mute expires by its timestamp passing: there is no sweep and no timer, and an
    // indefinite mute is a far-future value rather than a flag.
    DB::update(
        'UPDATE participants SET muted_until = :until WHERE conversation_id = :cid AND user_id = :uid',
        ['until' => now()->subMinute()->toDateTimeString(), 'cid' => $cid, 'uid' => $author->id],
    );

    Queue::fake([SendPushNotification::class]);

    app(ReactMessage::class)->set($message, $others[0], '❤️');

    Queue::assertPushed(
        SendPushNotification::class,
        fn (SendPushNotification $job) => $job->deviceId === $devices[(int) $author->id],
    );
});

/* The payload is the same payload */

it('dispatches a wake byte-identical to a message push apart from the conversation', function () {
    // Installed before anything can push: an unfaked Firebase client raises an unclassified
    // error that `SendPushNotification` treats as a dead token and CLEARS, silently disarming
    // the fixture for everything after it.
    $sent = fakeMessaging();

    ['token' => $ravi, 'user' => $author] = signIn('ravi@example.com', 'ravi_k');

    $reacted = Conversation::factory()->group($author)->withMembers(1)->create();
    $ordinary = Conversation::factory()->group($author)->withMembers(1)->create();

    $peerOf = fn (Conversation $c) => (int) DB::table('participants')
        ->where('conversation_id', $c->id)->where('user_id', '<>', $author->id)->value('user_id');

    $message = (int) send($ravi, (int) $reacted->id, 'worth a heart')
        ->assertStatus(201)->json('d.message_id');

    /*
     * ONE eligible device, in both conversations, so the comparison below is two payloads for
     * one device rather than two payloads for two tokens -- and created AFTER the send,
     * because `FanOutMessage` excludes the sending DEVICE rather than the sending user: an
     * author's second device is woken by their own message, correctly, and that wake is not
     * what this compares.
     */
    $device = (int) Device::factory()->for($author)->create()->id;

    // Neither peer holds a device, so nothing has reached FCM yet.
    expect($sent)->toHaveCount(0);

    app(ReactMessage::class)->set($message, $peerOf($reacted), '👍');

    app(SendMessage::class)->handle(new SendMessageData(
        conversationId: (int) $ordinary->id,
        senderId: $peerOf($ordinary),
        senderDeviceId: null,
        clientId: (string) Str::uuid(),
        type: 'text',
        body: 'an ordinary message',
    ));

    expect($sent)->toHaveCount(2);

    [$reactionWake, $messagePush] = $sent->getArrayCopy();

    $normalise = function (array $payload) {
        $payload['data']['cid'] = 'X';

        return $payload;
    };

    // The SAME job, the same content-free data-only payload, the same shared collapse key, the
    // same TTL -- because nothing on the reaction path constructs a payload. That is the whole
    // of the push half of reactions.
    expect($normalise($reactionWake))->toBe($normalise($messagePush))
        ->and($reactionWake['data']['cid'])->toBe((string) $reacted->id)
        ->and($messagePush['data']['cid'])->toBe((string) $ordinary->id)
        ->and($reactionWake)->not->toHaveKey('notification')
        ->and($device)->toBeInt();

    // An observer learns only that activity occurred in one identified conversation: nothing
    // names the reactor, the emoji, the message, or the fact that the activity was a reaction
    // at all.
    $raw = json_encode($reactionWake, JSON_THROW_ON_ERROR);

    foreach (['emoji', '👍', 'react', 'message_id', 'sender', 'body'] as $forbidden) {
        expect($raw)->not->toContain($forbidden);
    }
});
