<?php

declare(strict_types=1);

use App\Jobs\SendPushNotification;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;

/** The raw column, which is the state everything else is derived from. */
function mrqAcceptedAt(int $cid, int $userId): ?string
{
    return DB::scalar(
        'SELECT accepted_at FROM participants WHERE conversation_id = ? AND user_id = ?',
        [$cid, $userId],
    );
}

/** The requester's own conversation row as their client receives it. */
function mrqRow(string $token, int $cid): array
{
    $row = conversationIn(delta($token), $cid);

    expect($row)->not->toBeNull();

    return (array) $row;
}

it('holds a stranger first contact as a request, and tells each side its own half', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = requestPair();

    // The column first: the initiator consented by opening it, the recipient has said nothing.
    expect(mrqAcceptedAt($cid, $raviId))->not->toBeNull()
        ->and(mrqAcceptedAt($cid, $ashaId))->toBeNull();

    send($ravi, $cid, 'hi, we met at the conference')->assertStatus(201);

    $recipient = mrqRow($asha, $cid);
    $requester = mrqRow($ravi, $cid);

    // TWO FIELDS OUT OF ONE COLUMN, and each reader sees ONLY their own. A serialiser that
    // emitted both to both would satisfy any test that only checked for presence, so the
    // absence is asserted by name on each side.
    expect($recipient['request'])->toBeTrue()
        ->and($recipient)->not->toHaveKey('pending')
        ->and($requester['pending'])->toBeTrue()
        ->and($requester)->not->toHaveKey('request');
});

it('carries neither field once the conversation is accepted, on either side', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = requestPair();

    acceptConversation($asha, $cid)->assertNoContent();

    foreach ([mrqRow($ravi, $cid), mrqRow($asha, $cid)] as $row) {
        expect($row)->not->toHaveKey('request')
            ->and($row)->not->toHaveKey('pending');
    }
});

it('accepts both sides at creation when the two already share a group', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    createGroup($ravi, ['asha'])->assertStatus(201);

    $cid = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $ashaUser->id])
        ->assertOk()
        ->json('conversation.id');

    expect(mrqAcceptedAt($cid, (int) $ashaUser->id))->not->toBeNull();

    $row = mrqRow($asha, $cid);

    expect($row)->not->toHaveKey('request')
        ->and(mrqRow($ravi, $cid))->not->toHaveKey('pending');
});

it('is not a tie when the shared group is one of them has left', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $group = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$group}/participants/me")
        ->assertNoContent();

    $cid = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $ashaUser->id])
        ->assertOk()
        ->json('conversation.id');

    // `left_at IS NULL` on both sides of the tie, so a departed co-member is a stranger again
    // -- which is the same rule every other membership predicate in the product applies.
    expect(mrqAcceptedAt($cid, (int) $ashaUser->id))->toBeNull();
});

it('never re-judges a conversation that already exists', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = requestPair();

    // Re-opening it does not accept it...
    $again = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $ashaId])
        ->assertOk()
        ->json('conversation.id');

    expect($again)->toBe($cid)
        ->and(mrqAcceptedAt($cid, $ashaId))->toBeNull();

    acceptConversation($asha, $cid)->assertNoContent();
    $accepted = mrqAcceptedAt($cid, $ashaId);

    // ...and re-opening it after acceptance does not turn it back into one, which is the
    // direction that would actually hurt: the recipient's chat would drop out of their list
    // because the requester tapped a handle again.
    test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $ashaId])
        ->assertOk();

    expect(mrqAcceptedAt($cid, $ashaId))->toBe($accepted);
});

it('accepts Saved Messages by construction', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    $saved = collect(delta($ravi)['conversations'])
        ->firstWhere('member_count', 1);

    expect($saved)->not->toBeNull()
        ->and($saved)->not->toHaveKey('request')
        ->and($saved)->not->toHaveKey('pending')
        ->and(mrqAcceptedAt((int) $saved['id'], (int) $raviUser->id))->not->toBeNull();
});

it('accepts on a reply, in the same write the send already makes', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = requestPair();

    send($ravi, $cid, 'hello')->assertStatus(201);
    expect(mrqAcceptedAt($cid, $ashaId))->toBeNull();

    send($asha, $cid, 'do I know you?')->assertStatus(201);

    expect(mrqAcceptedAt($cid, $ashaId))->not->toBeNull()
        ->and(mrqRow($asha, $cid))->not->toHaveKey('request')
        // The requester's `pending` clears in the same breath -- it is derived from the
        // recipient's column, and the send bumps `conversations .updated_at`, which is how the
        // requester's delta returns the row at all.
        ->and(mrqRow($ravi, $cid))->not->toHaveKey('pending');
});

it('accepts through the endpoint, idempotently, and answers 204 either way', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = requestPair();

    acceptConversation($asha, $cid)->assertNoContent();
    $first = mrqAcceptedAt($cid, $ashaId);

    $before = (string) DB::scalar('SELECT updated_at FROM participants WHERE conversation_id = ? AND user_id = ?', [$cid, $ashaId]);

    acceptConversation($asha, $cid)->assertNoContent();

    // A repeat call keeps the instant consent was actually given AND writes nothing, so an
    // outbox draining the same request twice cannot page the row into every device's delta a
    // second time.
    expect(mrqAcceptedAt($cid, $ashaId))->toBe($first)
        ->and((string) DB::scalar('SELECT updated_at FROM participants WHERE conversation_id = ? AND user_id = ?', [$cid, $ashaId]))
        ->toBe($before);
});

it('answers accept for somebody else conversation exactly as for one that does not exist', function () {
    ['cid' => $cid] = requestPair();
    ['token' => $stranger] = signIn('mrq-stranger@example.com', 'mrq_stranger');

    $foreign = acceptConversation($stranger, $cid);
    $absent = acceptConversation($stranger, 9_999_999);

    expect($foreign->getStatusCode())->toBe(404)
        ->and($foreign->getContent())->toBe($absent->getContent())
        ->and($foreign->json('error.code'))->toBe('not_found');
});

it('keeps a request out of the badge and puts it back on acceptance', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = requestPair();

    send($ravi, $cid, 'one')->assertStatus(201);
    send($ravi, $cid, 'two')->assertStatus(201);

    $payload = delta($asha);

    // The ROW is served -- the recipient has to be able to see and answer the request -- and
    // only the badge withholds it. Those two are separate mechanisms and this asserts both,
    // because excluding the row would be an easy way to make the badge right and the feature
    // useless.
    expect(conversationIn($payload, $cid)['unread_count'])->toBe(2)
        ->and($payload['badge'])->toBe(0);

    acceptConversation($asha, $cid)->assertNoContent();

    expect(delta($asha)['badge'])->toBe(2);
});

it('sends no push to an unaccepted recipient while the socket frame still delivers', function () {
    ['ravi' => $ravi, 'asha_id' => $ashaId, 'ravi_id' => $raviId, 'cid' => $cid] = requestPair();

    $ashaDevice = (int) DB::table('devices')->where('user_id', $ashaId)->value('id');

    // A device that WOULD be woken: a token, no live socket. The only thing separating this
    // from `FanOutTest`'s "queues a push for a recipient with no live socket and a token" is
    // the acceptance.
    DB::update(
        'UPDATE devices SET push_token = :t, socket_connected_at = NULL WHERE id = :id',
        ['t' => 'fcm-asha', 'id' => $ashaDevice],
    );

    $recorder = recordBroadcasts();
    Queue::fake([SendPushNotification::class]);

    // The queue runs synchronously here, so the send itself drives the fan-out --
    // `FanOutMessage` is deliberately NOT faked, only the push job it decides about.
    send($ravi, $cid, 'hi')->assertStatus(201);

    Queue::assertNothingPushed();

    // The frame is not withheld: the exclusion is PUSH ONLY, so an open client watches the
    // request arrive and can answer it immediately.
    expect($recorder->sent)->toHaveCount(1)
        ->and($recorder->sent[0]['event'])->toBe('msg.new')
        ->and($recorder->sent[0]['channels'])->toContain('private-user.'.$ashaId)
        ->and($recorder->sent[0]['channels'])->toContain('private-user.'.$raviId);

    DB::update('UPDATE participants SET accepted_at = now() WHERE conversation_id = ? AND user_id = ?', [$cid, $ashaId]);

    send($ravi, $cid, 'still there?')->assertStatus(201);

    Queue::assertPushed(
        SendPushNotification::class,
        fn (SendPushNotification $job) => $job->deviceId === $ashaDevice && $job->conversationId === $cid,
    );
});

it('leaves every participation that existed before the gate accepted', function () {
    ['cid' => $cid, 'ravi_id' => $raviId, 'asha_id' => $ashaId] = requestPair();

    /*
     * RISK 1 OF THE DESIGN, ASSERTED AGAINST THE MIGRATION FILE ITSELF rather than against a
     * copy of its statements: `down()` puts the schema back into the pre-gate world with the
     * participant rows intact, and `up()` is then the real thing running over real history. A
     * test that re-typed the backfill would agree with itself for ever.
     *
     * Postgres DDL is transactional, so both run inside the transaction `RefreshDatabase`
     * already wraps this test in and nothing survives it.
     */
    $migration = require database_path('migrations/2026_09_02_100000_add_accepted_at_to_participants.php');

    $migration->down();
    $migration->up();

    $rows = DB::select('SELECT accepted_at, joined_at FROM participants');

    expect($rows)->not->toBeEmpty();

    foreach ($rows as $row) {
        // Accepted, and dated when the participation began rather than when the deploy ran --
        // so the history keeps its own instants.
        expect($row->accepted_at)->not->toBeNull()
            ->and($row->accepted_at)->toBe($row->joined_at);
    }

    // Including the one that WAS a request a moment ago: nothing that exists when the
    // migration runs may become a request.
    expect(mrqAcceptedAt($cid, $ashaId))->not->toBeNull()
        ->and(mrqAcceptedAt($cid, $raviId))->not->toBeNull();

    expect(DB::scalar(<<<'SQL'
        SELECT column_default FROM information_schema.columns
         WHERE table_name = 'participants' AND column_name = 'accepted_at'
    SQL))->toBe('now()');
});
