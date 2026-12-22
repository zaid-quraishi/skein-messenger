<?php

declare(strict_types=1);

use App\Actions\Messaging\CreateSystemMessage;
use App\Exceptions\ApiException;
use App\Models\Conversation;
use App\Models\User;
use App\Support\Preview;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;

/**
 * Server-authored conversation events: the minting path, the body contract, the preview
 * marker, and the unread arithmetic around them.
 *
 * `EditDeleteTest` covers the other half -- that no user can reach one through edit, delete or
 * a client-supplied `type`.
 */
function unreadFor(string $token, int $cid): int
{
    $payload = test()->withToken($token)->getJson('/api/v1/conversations')->assertOk()->json();

    return (int) conversationIn($payload, $cid)['unread_count'];
}

it('gives two system messages in one conversation distinct seqs and treats neither as a duplicate', function () {
    ['ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $mint = app(CreateSystemMessage::class);

    $a = $mint->handle($cid, SystemEvent::memberAdded($raviId, $ashaId));
    $b = $mint->handle($cid, SystemEvent::memberRemoved($raviId, $ashaId));

    expect($a['seq'])->toBe(1)
        ->and($b['seq'])->toBe(2)
        ->and($a['rev'])->toBe(1)
        ->and($b['rev'])->toBe(2)
        ->and($a['message_id'])->not->toBe($b['message_id']);

    expect(DB::table('messages')->where('conversation_id', $cid)->where('type', 'system')->count())->toBe(2)
        ->and((int) DB::table('conversations')->find($cid)->last_seq)->toBe(2);
});

it('mints a system message unattributed on every column that could attribute it', function () {
    ['ravi_id' => $raviId, 'cid' => $cid] = pair();

    $system = app(CreateSystemMessage::class)->handle($cid, SystemEvent::memberLeft($raviId));

    $row = DB::table('messages')->find($system['message_id']);

    expect($row->type)->toBe('system')
        ->and($row->sender_id)->toBeNull()
        ->and($row->sender_device_id)->toBeNull()
        ->and($row->client_id)->toBeNull()
        // The chat-list row must render with no sender prefix in front of it.
        ->and(DB::table('conversations')->find($cid)->last_message_sender_id)->toBeNull();
});

it('puts the marker in the chat-list preview and never the JSON body', function () {
    ['ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $mint = app(CreateSystemMessage::class);

    foreach ([
        SystemEvent::memberAdded($raviId, $ashaId),
        SystemEvent::titleChanged($raviId, 'Sunday football'),
        SystemEvent::avatarChanged($raviId),
    ] as $event) {
        $mint->handle($cid, $event);

        $preview = DB::table('conversations')->find($cid)->last_message_preview;

        expect($preview)->toBe(Preview::MARKER.$event->kind)
            ->and($preview)->not->toContain('{')
            ->and($preview)->not->toContain('"k"');
    }
});

it('mints every one of the twelve kinds and nothing else', function () {
    ['ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $events = [
        SystemEvent::groupCreated($raviId, 'Sunday football'),
        SystemEvent::memberAdded($raviId, $ashaId),
        SystemEvent::memberRemoved($raviId, $ashaId),
        SystemEvent::memberLeft($ashaId),
        SystemEvent::memberPromoted($raviId, $ashaId),
        SystemEvent::memberDemoted($raviId, $ashaId),
        SystemEvent::titleChanged($raviId, 'Sunday football'),
        SystemEvent::avatarChanged($raviId),
        SystemEvent::timerChanged($raviId, 86_400),
        SystemEvent::memberJoined($ashaId),
        SystemEvent::descriptionChanged($raviId),
        SystemEvent::permissionsChanged($raviId, 'members_can_send', false),
    ];

    expect(array_map(fn (SystemEvent $e) => $e->kind, $events))->toBe(SystemEvent::KINDS);

    $mint = app(CreateSystemMessage::class);

    foreach ($events as $event) {
        $mint->handle($cid, $event);
    }

    $bodies = DB::table('messages')->where('conversation_id', $cid)->orderBy('seq')
        ->pluck('body')->map(fn (string $b) => json_decode($b, true, flags: JSON_THROW_ON_ERROR))->all();

    // Machine-readable and language-neutral: ids and enum values, no prose.
    expect($bodies[0])->toBe(['k' => 'group_created', 'a' => $raviId, 'v' => 'Sunday football'])
        ->and($bodies[1])->toBe(['k' => 'member_added', 'a' => $raviId, 't' => [$ashaId]])
        ->and($bodies[2])->toBe(['k' => 'member_removed', 'a' => $raviId, 't' => [$ashaId]])
        ->and($bodies[3])->toBe(['k' => 'member_left', 'a' => $ashaId])
        ->and($bodies[4])->toBe(['k' => 'member_promoted', 'a' => $raviId, 't' => [$ashaId], 'r' => 'admin'])
        ->and($bodies[5])->toBe(['k' => 'member_demoted', 'a' => $raviId, 't' => [$ashaId], 'r' => 'member'])
        ->and($bodies[6])->toBe(['k' => 'title_changed', 'a' => $raviId, 'v' => 'Sunday football'])
        ->and($bodies[7])->toBe(['k' => 'avatar_changed', 'a' => $raviId])
        // `v` is machine-readable seconds AS A STRING — the reading client words it.
        ->and($bodies[8])->toBe(['k' => 'timer_changed', 'a' => $raviId, 'v' => '86400'])
        ->and($bodies[9])->toBe(['k' => 'member_joined', 'a' => $ashaId])
        ->and($bodies[10])->toBe(['k' => 'description_changed', 'a' => $raviId])
        ->and($bodies[11])->toBe(['k' => 'permissions_changed', 'a' => $raviId, 'v' => 'members_can_send=off']);
});

it('carries a null actor for succession, so no user is credited with it', function () {
    ['asha_id' => $ashaId, 'cid' => $cid] = pair();

    $event = SystemEvent::memberPromoted(null, $ashaId);
    $system = app(CreateSystemMessage::class)->handle($cid, $event);

    expect(json_decode(DB::table('messages')->find($system['message_id'])->body, true))
        ->toBe(['k' => 'member_promoted', 'a' => null, 't' => [$ashaId], 'r' => 'admin']);

    // No actor means no watermark advance: nobody performed it.
    expect((int) DB::table('participants')->where('conversation_id', $cid)->where('user_id', $ashaId)
        ->value('last_read_seq'))->toBe(0);
});

it('stores a byte-identical body whatever language the acting client asks for', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $bodies = [];

    foreach (['en-GB', 'hi-IN', 'ja-JP,ja;q=0.9', 'ar-EG'] as $language) {
        /*
         * Set on the request the way a real client would, not just on the app locale: the
         * point is that nothing between the header and the column can reach the body. There is
         * no formatting, no translation and no float in it to be locale-sensitive in the first
         * place -- this test exists so that stays true when someone later reaches for a helper
         * that is.
         */
        $this->withToken($ravi)->withHeader('Accept-Language', $language)
            ->getJson('/api/v1/conversations')->assertOk();

        $system = app(CreateSystemMessage::class)
            ->handle($cid, SystemEvent::memberAdded($raviId, $ashaId));

        $bodies[] = DB::table('messages')->find($system['message_id'])->body;
    }

    expect(array_unique($bodies))->toHaveCount(1)
        ->and($bodies[0])->toBe('{"k":"member_added","a":'.$raviId.',"t":['.$ashaId.']}');
});

it('keeps a non-ASCII title intact and unescaped in the stored body', function () {
    ['ravi_id' => $raviId, 'cid' => $cid] = pair();

    $title = 'Sunday football ⚽ रविवार';

    $system = app(CreateSystemMessage::class)
        ->handle($cid, SystemEvent::titleChanged($raviId, $title));

    expect(json_decode(DB::table('messages')->find($system['message_id'])->body, true)['v'])->toBe($title)
        ->and(DB::table('messages')->find($system['message_id'])->body)->toContain('⚽');
});

it('accrues one unread from a system message for a participant sitting below it', function () {
    ['asha' => $asha, 'asha_id' => $ashaId, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    /*
     * Arranged without a single message row, because unread is `last_seq - last_read_seq` and
     * nothing else. Asha has read to 40 of 40.
     */
    DB::update('UPDATE conversations SET last_seq = 40, last_rev = 40 WHERE id = :cid', ['cid' => $cid]);
    DB::update(
        'UPDATE participants SET last_read_seq = 40, last_delivered_seq = 40
          WHERE conversation_id = :cid AND user_id = :uid',
        ['cid' => $cid, 'uid' => $ashaId],
    );

    expect(unreadFor($asha, $cid))->toBe(0);

    $system = app(CreateSystemMessage::class)
        ->handle($cid, SystemEvent::titleChanged($raviId, 'Sunday football'));

    expect($system['seq'])->toBe(41);

    expect(unreadFor($asha, $cid))->toBe(1)
        ->and(DB::table('messages')->where('conversation_id', $cid)->count())->toBe(1);
});

it('leaves the acting participant at zero unread, on their other devices too', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    // A second device of Ravi's. Same user, same watermarks -- watermarks are participant
    // state, so "on this device" is not a thing they can be.
    ['token' => $raviSecond] = signIn('ravi@example.com', username: null, deviceName: 'Pixel 9');

    DB::update('UPDATE conversations SET last_seq = 40, last_rev = 40 WHERE id = :cid', ['cid' => $cid]);
    DB::update(
        'UPDATE participants SET last_read_seq = 40, last_delivered_seq = 40
          WHERE conversation_id = :cid AND user_id = :uid',
        ['cid' => $cid, 'uid' => $raviId],
    );

    $system = app(CreateSystemMessage::class)
        ->handle($cid, SystemEvent::titleChanged($raviId, 'Sunday football'));

    expect($system['seq'])->toBe(41)
        ->and(unreadFor($ravi, $cid))->toBe(0)
        ->and(unreadFor($raviSecond, $cid))->toBe(0);

    $row = DB::table('participants')->where('conversation_id', $cid)->where('user_id', $raviId)->first();

    // Read implies delivered, so nothing is left read-but-not-delivered.
    expect((int) $row->last_read_seq)->toBe(41)
        ->and((int) $row->last_delivered_seq)->toBe(41)
        ->and($row->last_read_at)->not->toBeNull()
        ->and($row->last_delivered_at)->not->toBeNull();
});

it('never moves the delivered watermark backwards when advancing read for the actor', function () {
    ['ravi_id' => $raviId, 'cid' => $cid] = pair();

    DB::update('UPDATE conversations SET last_seq = 40, last_rev = 40 WHERE id = :cid', ['cid' => $cid]);
    DB::update(
        'UPDATE participants SET last_read_seq = 10, last_delivered_seq = 40
          WHERE conversation_id = :cid AND user_id = :uid',
        ['cid' => $cid, 'uid' => $raviId],
    );

    app(CreateSystemMessage::class)->handle($cid, SystemEvent::avatarChanged($raviId));

    $row = DB::table('participants')->where('conversation_id', $cid)->where('user_id', $raviId)->first();

    expect((int) $row->last_read_seq)->toBe(41)
        ->and((int) $row->last_delivered_seq)->toBe(41);
});

it('does not advance the watermark of an actor whose membership has already ended', function () {
    ['ravi_id' => $raviId, 'cid' => $cid] = pair();

    // The membership transaction's shape: the participants write runs BEFORE the system
    // message, so a leaver's row already carries left_at by the time the advance would run. No
    // branch decides this -- the guard does.
    DB::update(
        'UPDATE participants SET left_at = now() WHERE conversation_id = :cid AND user_id = :uid',
        ['cid' => $cid, 'uid' => $raviId],
    );

    $system = app(CreateSystemMessage::class)->handle($cid, SystemEvent::memberLeft($raviId));

    expect($system['seq'])->toBe(1)
        ->and((int) DB::table('participants')->where('conversation_id', $cid)->where('user_id', $raviId)
            ->value('last_read_seq'))->toBe(0);
});

it('writes the title only when a caller passes one to allocate', function () {
    $creator = User::factory()->create();
    $conversation = Conversation::factory()->group($creator)->create();
    $cid = (int) $conversation->id;

    $mint = app(CreateSystemMessage::class);

    // The single-shot path never writes the column, whatever the kind says.
    $mint->handle($cid, SystemEvent::titleChanged((int) $creator->id, 'Ignored'));
    expect(DB::table('conversations')->find($cid)->title)->toBe('Sunday football');

    /*
     * A caller that DID decide to change it passes the title through step 1, so the column and
     * the counters move under the same single row lock rather than in a second write.
     */
    DB::transaction(function () use ($mint, $cid, $creator) {
        ['seq' => $seq, 'rev' => $rev] = $mint->allocate($cid, SystemEvent::TITLE_CHANGED, 'Five-a-side');
        $mint->insert($cid, $seq, $rev, SystemEvent::titleChanged((int) $creator->id, 'Five-a-side'));
    });

    $row = DB::table('conversations')->find($cid);

    expect($row->title)->toBe('Five-a-side')
        ->and((int) $row->last_seq)->toBe(3)
        ->and($row->last_message_preview)->toBe(Preview::MARKER.'title_changed');
});

it('rolls back the allocation and writes nothing when the conversation does not exist', function () {
    ['cid' => $cid] = pair();

    $before = DB::table('conversations')->find($cid);

    expect(fn () => app(CreateSystemMessage::class)->handle(999999, SystemEvent::memberLeft(1)))
        ->toThrow(ApiException::class);

    $after = DB::table('conversations')->find($cid);

    expect((int) $after->last_seq)->toBe((int) $before->last_seq)
        ->and((int) $after->last_rev)->toBe((int) $before->last_rev)
        ->and(DB::table('messages')->count())->toBe(0);
});
