<?php

declare(strict_types=1);

use App\Events\MessageCreated;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;
use Illuminate\Support\Str;
use Tests\Support\Media;

it('assigns seq and rev under a lock and denormalises in the same transaction', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $response = send($ravi, $cid, 'hey')->assertStatus(201);

    expect($response->json('v'))->toBe(1)
        ->and($response->json('t'))->toBe('msg.ack')
        ->and($response->json('cid'))->toBe((string) $cid)
        ->and($response->json('d.seq'))->toBe(1)
        ->and($response->json('d.rev'))->toBe(1)
        ->and($response->json())->not->toHaveKey('id');

    $conversation = DB::table('conversations')->find($cid);
    $message = DB::table('messages')->find($response->json('d.message_id'));

    expect((int) $conversation->last_seq)->toBe(1)
        ->and((int) $conversation->last_rev)->toBe(1)
        ->and($conversation->last_message_preview)->toBe('hey')
        ->and((int) $conversation->last_message_sender_id)->toBe($raviId)
        // now() is the transaction timestamp, so these are bit-identical.
        ->and($conversation->last_message_at)->toBe($message->created_at);

    // The sender has read their own message.
    $participant = DB::table('participants')->where('conversation_id', $cid)
        ->where('user_id', $raviId)->first();

    expect((int) $participant->last_read_seq)->toBe(1)
        ->and((int) $participant->last_delivered_seq)->toBe(1);
});

it('allocates contiguous seq and rev across senders with no gaps', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $seqs = [];

    foreach ([$ravi, $asha, $ravi, $asha, $ravi] as $token) {
        $seqs[] = send($token, $cid, 'x')->assertStatus(201)->json('d.seq');
    }

    expect($seqs)->toBe([1, 2, 3, 4, 5]);
    expect(DB::table('messages')->where('conversation_id', $cid)->pluck('rev')->map(fn ($r) => (int) $r)->all())
        ->toBe([1, 2, 3, 4, 5]);
});

it('deduplicates on client_id, returning a byte-identical body with 200', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $clientId = (string) Str::uuid();

    $first = send($ravi, $cid, 'hey', $clientId)->assertStatus(201);
    $second = send($ravi, $cid, 'completely different', $clientId)->assertStatus(200);

    expect($second->getContent())->toBe($first->getContent());

    // Nothing moved: no second row, no counter advance, no preview change.
    expect(DB::table('messages')->where('conversation_id', $cid)->count())->toBe(1);

    $conversation = DB::table('conversations')->find($cid);
    expect((int) $conversation->last_seq)->toBe(1)
        ->and((int) $conversation->last_rev)->toBe(1)
        ->and($conversation->last_message_preview)->toBe('hey');
});

it('returns the original conversation on a dedupe hit that names a different one', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();
    ['user' => $bo] = signIn('bo@example.com', 'bo_carter');

    $other = (int) $this->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $bo->id])
        ->json('conversation.id');

    $clientId = (string) Str::uuid();

    send($ravi, $cid, 'hey', $clientId)->assertStatus(201);

    $retry = test()->withToken($ravi)->postJson("/api/v1/conversations/{$other}/messages", [
        'client_id' => $clientId,
        'd' => ['body' => 'hey'],
    ])->assertStatus(200);

    expect($retry->json('cid'))->toBe((string) $cid);
    expect(DB::table('messages')->where('conversation_id', $other)->count())->toBe(0);
    expect((int) DB::table('conversations')->find($other)->last_seq)->toBe(0);
});

it('resolves a retry from a sender who is no longer a participant', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $clientId = (string) Str::uuid();
    $first = send($ravi, $cid, 'hey', $clientId)->assertStatus(201);

    // The dedupe probe runs BEFORE authorisation, so this still resolves.
    DB::table('participants')->where('conversation_id', $cid)->where('user_id', $raviId)
        ->update(['left_at' => now()]);

    $retry = send($ravi, $cid, 'hey', $clientId)->assertStatus(200);

    expect($retry->getContent())->toBe($first->getContent());
});

it('fails identically for a nonexistent conversation and one the sender does not participate in', function () {
    ['ravi' => $ravi] = pair();
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha2@example.com', 'asha2');
    ['user' => $bo] = signIn('bo@example.com', 'bo_carter');

    $foreign = (int) $this->withToken($asha)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $bo->id])
        ->json('conversation.id');

    $onForeign = send($ravi, $foreign, 'hey');
    $onNothing = send($ravi, 999999, 'hey');

    $onForeign->assertStatus(404)->assertJsonPath('error.code', 'not_found');
    expect($onForeign->getContent())->toBe($onNothing->getContent())
        ->and($ashaUser->id)->toBeGreaterThan(0);

    expect((int) DB::table('conversations')->find($foreign)->last_seq)->toBe(0);
});

it('rejects a missing or malformed client_id before anything else', function (mixed $clientId) {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $body = ['d' => ['body' => 'hey']];

    if ($clientId !== null) {
        $body['client_id'] = $clientId;
    }

    test()->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/messages", $body)
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');

    expect((int) DB::table('conversations')->find($cid)->last_seq)->toBe(0);
})->with([
    'missing' => [null],
    'not a uuid' => ['nope'],
    'empty' => [''],
]);

it('rejects a body cid that disagrees with the path', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    send($ravi, $cid, 'hey', null, ['cid' => (string) ($cid + 1)])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');
});

it('derives sender and device from the session, discarding anything the payload claims', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $response = send($ravi, $cid, 'hey', null, [
        'd' => [
            'body' => 'hey', 'type' => 'text',
            'sender_id' => $ashaId, 'sender_device_id' => 9999,
            'id' => 12345, 'seq' => 500, 'rev' => 500,
            'edited_at' => '2020-01-01T00:00:00Z', 'deleted_at' => '2020-01-01T00:00:00Z',
        ],
    ])->assertStatus(201);

    $message = DB::table('messages')->find($response->json('d.message_id'));

    expect((int) $message->sender_id)->toBe($raviId)
        ->and($message->sender_device_id)->not->toBeNull()
        ->and((int) $message->seq)->toBe(1)
        ->and($message->edited_at)->toBeNull()
        ->and($message->deleted_at)->toBeNull()
        ->and($response->json('d.seq'))->toBe(1);
});

it('accepts the three client types, defaults an omitted one, and consumes no seq otherwise', function (
    mixed $type,
    bool $withAttachment,
    int $status,
    ?string $field,
) {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $payload = ['client_id' => (string) Str::uuid(), 'd' => ['body' => 'hey']];

    if ($type !== 'OMIT') {
        $payload['d']['type'] = $type;
    }

    if ($withAttachment) {
        $kind = $type === 'voice' ? 'voice' : 'image';
        $payload['d']['attachment_id'] = Media::attachment($raviId, $kind)->id;

        // A voice message carries no caption, so the shared body must go.
        if ($type === 'voice') {
            unset($payload['d']['body']);
        }
    }

    $response = test()->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/messages", $payload);

    $response->assertStatus($status);

    if ($field !== null) {
        $response->assertJsonPath('error.code', 'validation_failed')
            ->assertJsonPath("error.fields.{$field}", [$type === 'media' || $type === 'voice' ? 'required' : 'unsupported']);
    }

    expect((int) DB::table('conversations')->find($cid)->last_seq)->toBe($status === 201 ? 1 : 0);
})->with([
    'text' => ['text', false, 201, null],
    'omitted' => ['OMIT', false, 201, null],
    'system' => ['system', false, 422, 'type'],
    'media with no attachment' => ['media', false, 422, 'attachment_id'],
    'voice with no attachment' => ['voice', false, 422, 'attachment_id'],
    'media with one' => ['media', true, 201, null],
    'voice with one' => ['voice', true, 201, null],
    'nonsense' => ['banana', false, 422, 'type'],
    'call is reserved' => ['call', false, 422, 'type'],
]);

it('dispatches MessageCreated after commit and nothing at all on a rollback', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    Event::fake([MessageCreated::class]);

    send($ravi, $cid, 'hey')->assertStatus(201);
    Event::assertDispatched(MessageCreated::class, 1);

    // A send that never allocates dispatches nothing.
    send($ravi, 999999, 'hey')->assertStatus(404);
    Event::assertDispatched(MessageCreated::class, 1);

    // Neither does a deduplicated one.
    $clientId = (string) Str::uuid();
    send($ravi, $cid, 'again', $clientId)->assertStatus(201);
    send($ravi, $cid, 'again', $clientId)->assertStatus(200);
    Event::assertDispatched(MessageCreated::class, 2);
});

it('rides rev on the ack so the sender can advance its cursor without a round trip', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $first = send($ravi, $cid, 'one')->assertStatus(201);
    $second = send($ravi, $cid, 'two')->assertStatus(201);

    expect($second->json('d.rev'))->toBe($first->json('d.rev') + 1);
});
