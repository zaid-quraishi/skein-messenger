<?php

declare(strict_types=1);

use App\Actions\Messaging\CreateSystemMessage;
use App\Events\MessageDeleted;
use App\Events\MessageEdited;
use App\Support\MessageSerialiser;
use App\Support\Preview;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;
use Illuminate\Support\Facades\Storage;
use Tests\Support\Download;
use Tests\Support\Media;

it('edits a message, advancing rev but not seq and not reordering the chat list', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->assertStatus(201)->json('d.message_id');

    $before = DB::table('conversations')->find($cid);

    $response = $this->withToken($ravi)->patchJson("/api/v1/messages/{$id}", ['d' => ['body' => 'hey!']])
        ->assertOk();

    expect($response->json('t'))->toBe('msg.edit')
        ->and($response->json('cid'))->toBe((string) $cid)
        ->and($response->json('d.seq'))->toBe(1)
        ->and($response->json('d.rev'))->toBe(2)
        ->and($response->json('d.body'))->toBe('hey!')
        ->and($response->json('d.edited_at'))->not->toBeNull();

    $after = DB::table('conversations')->find($cid);

    expect((int) $after->last_seq)->toBe(1)
        ->and((int) $after->last_rev)->toBe(2)
        // Neither field that orders the chat list is touched by an edit.
        ->and($after->last_message_at)->toBe($before->last_message_at)
        ->and($after->last_message_sender_id)->toBe($before->last_message_sender_id)
        // The newest message's preview does refresh.
        ->and($after->last_message_preview)->toBe('hey!');
});

it('refreshes the preview only when the edited message is still the newest', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $first = (int) send($ravi, $cid, 'first')->json('d.message_id');
    send($ravi, $cid, 'second')->assertStatus(201);

    $this->withToken($ravi)->patchJson("/api/v1/messages/{$first}", ['d' => ['body' => 'edited']])
        ->assertOk();

    expect(DB::table('conversations')->find($cid)->last_message_preview)->toBe('second');
});

it('returns one indistinguishable 404 for every reason an edit can fail', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $mine = (int) send($ravi, $cid, 'mine')->json('d.message_id');
    $theirs = (int) send($asha, $cid, 'theirs')->json('d.message_id');
    $deleted = (int) send($ravi, $cid, 'doomed')->json('d.message_id');
    $this->withToken($ravi)->deleteJson("/api/v1/messages/{$deleted}")->assertOk();

    $system = app(CreateSystemMessage::class)->handle($cid, SystemEvent::memberAdded($raviId, $ashaId));

    // Past the fifteen-minute window.
    $stale = (int) send($ravi, $cid, 'stale')->json('d.message_id');
    DB::table('messages')->where('id', $stale)->update(['created_at' => now()->subHour()]);

    $revBefore = (int) DB::table('conversations')->find($cid)->last_rev;

    $responses = [];

    foreach ([$theirs, $deleted, $system['message_id'], $stale, 999999] as $target) {
        $responses[] = $this->withToken($ravi)
            ->patchJson("/api/v1/messages/{$target}", ['d' => ['body' => 'nope']])
            ->assertStatus(404)
            ->assertJsonPath('error.code', 'not_found')
            ->getContent();
    }

    expect(array_unique($responses))->toHaveCount(1);

    // Every failed edit rolled its allocation back.
    expect((int) DB::table('conversations')->find($cid)->last_rev)->toBe($revBefore)
        ->and($mine)->toBeGreaterThan(0);
});

it('tombstones a delete, keeping the seq and clearing the body', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    send($ravi, $cid, 'keeper')->assertStatus(201);
    $id = (int) send($ravi, $cid, 'doomed')->assertStatus(201)->json('d.message_id');

    $response = $this->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    expect($response->json('t'))->toBe('msg.delete')
        ->and($response->json('d.seq'))->toBe(2)
        ->and($response->json('d.rev'))->toBe(3)
        ->and($response->json('d.deleted_at'))->not->toBeNull();

    $row = DB::table('messages')->find($id);

    expect($row)->not->toBeNull()
        ->and($row->body)->toBeNull()
        ->and((int) $row->seq)->toBe(2)
        ->and($row->deleted_at)->not->toBeNull();

    expect(DB::table('conversations')->find($cid)->last_message_preview)->toBe(Preview::DELETED);
});

it('short-circuits a repeat delete with no transaction, no rev and no event', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'doomed')->json('d.message_id');

    $first = $this->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();
    $revAfterFirst = (int) DB::table('conversations')->find($cid)->last_rev;

    Event::fake([MessageDeleted::class]);

    $second = $this->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    expect($second->getContent())->toBe($first->getContent())
        ->and((int) DB::table('conversations')->find($cid)->last_rev)->toBe($revAfterFirst);

    Event::assertNotDispatched(MessageDeleted::class);
});

it('never allows a user to edit or delete a system message', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $event = SystemEvent::memberAdded($raviId, $ashaId);
    $system = app(CreateSystemMessage::class)->handle($cid, $event);

    $edit = $this->withToken($ravi)
        ->patchJson("/api/v1/messages/{$system['message_id']}", ['d' => ['body' => 'x']])
        ->assertStatus(404)->getContent();
    $delete = $this->withToken($ravi)
        ->deleteJson("/api/v1/messages/{$system['message_id']}")
        ->assertStatus(404)->getContent();

    $absentEdit = $this->withToken($ravi)->patchJson('/api/v1/messages/999999', ['d' => ['body' => 'x']])
        ->assertStatus(404)->getContent();
    $absentDelete = $this->withToken($ravi)->deleteJson('/api/v1/messages/999999')
        ->assertStatus(404)->getContent();

    expect(array_unique([$edit, $delete, $absentEdit, $absentDelete]))->toHaveCount(1);

    $row = DB::table('messages')->find($system['message_id']);

    expect($row->deleted_at)->toBeNull()->and($row->body)->toBe($event->body());
});

it('rejects a client-sent system type with a 422 that consumes no seq', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $before = DB::table('conversations')->find($cid);

    send($ravi, $cid, 'hey', extra: ['d' => ['type' => 'system', 'body' => 'hey']])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.type', ['unsupported']);

    $after = DB::table('conversations')->find($cid);

    expect((int) $after->last_seq)->toBe((int) $before->last_seq)
        ->and((int) $after->last_rev)->toBe((int) $before->last_rev)
        ->and(DB::table('messages')->where('conversation_id', $cid)->count())->toBe(0);
});

it('gives a system message its own seq through the same locked increment', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    send($ravi, $cid, 'first')->assertStatus(201);

    $a = app(CreateSystemMessage::class)->handle($cid, SystemEvent::memberAdded($raviId, $ashaId));
    $b = app(CreateSystemMessage::class)->handle($cid, SystemEvent::memberRemoved($raviId, $ashaId));

    expect($a['seq'])->toBe(2)->and($b['seq'])->toBe(3);

    $rows = DB::table('messages')->where('type', 'system')->get();

    foreach ($rows as $row) {
        expect($row->client_id)->toBeNull()
            ->and($row->sender_device_id)->toBeNull()
            ->and($row->sender_id)->toBeNull();
    }

    // Two system messages with no client_id are not duplicates of each other.
    expect($rows)->toHaveCount(2);
    expect((int) DB::table('conversations')->find($cid)->last_seq)->toBe(3);
});

it('broadcasts an edit and a delete to every participant channel', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');

    Event::fake([MessageEdited::class, MessageDeleted::class]);

    $this->withToken($ravi)->patchJson("/api/v1/messages/{$id}", ['d' => ['body' => 'hey!']])->assertOk();
    $this->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    Event::assertDispatched(MessageEdited::class, function (MessageEdited $event) use ($cid, $raviId, $ashaId) {
        $channels = array_map(fn ($c) => (string) $c, $event->broadcastOn());

        return $event->conversationId === $cid
            && $event->broadcastAs() === 'msg.edit'
            && $event->queue === 'fanout'
            && $event->broadcastWith()['v'] === 1
            && ! array_key_exists('id', $event->broadcastWith())
            && in_array('private-user.'.$raviId, $channels, true)
            && in_array('private-user.'.$ashaId, $channels, true);
    });

    Event::assertDispatched(MessageDeleted::class, fn (MessageDeleted $e) => $e->broadcastAs() === 'msg.delete'
        && $e->queue === 'fanout'
        && $e->broadcastWith()['d']['message_id'] === $id);
});

it('rejects an invalid body on edit without allocating a rev', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');
    $revBefore = (int) DB::table('conversations')->find($cid)->last_rev;

    $this->withToken($ravi)->patchJson("/api/v1/messages/{$id}", ['d' => ['body' => '   ']])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');

    expect((int) DB::table('conversations')->find($cid)->last_rev)->toBe($revBefore)
        ->and(DB::table('messages')->find($id)->body)->toBe('hey');
});

it('edits a caption, leaving the bound attachment and every metadata field untouched', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);

    $id = (int) Media::send($ravi, $cid, $attachment->id, d: ['body' => 'sunset'])
        ->assertStatus(201)->json('d.message_id');

    $before = (array) DB::table('attachments')->find($attachment->id);
    $conversationBefore = DB::table('conversations')->find($cid);

    $response = $this->withToken($ravi)
        ->patchJson("/api/v1/messages/{$id}", ['d' => ['body' => 'sunset from the roof']])
        ->assertOk();

    $message = DB::table('messages')->find($id);

    expect($response->json('d.body'))->toBe('sunset from the roof')
        ->and($response->json('d.edited_at'))->not->toBeNull()
        ->and($message->body)->toBe('sunset from the roof')
        ->and($message->type)->toBe('media')
        // seq and position are unchanged: an edit is a rev, never a seq.
        ->and((int) $message->seq)->toBe(1)
        ->and((array) DB::table('attachments')->find($attachment->id))->toBe($before)
        ->and(DB::table('conversations')->find($cid)->last_message_at)
        ->toBe($conversationBefore->last_message_at)
        ->and(DB::table('conversations')->find($cid)->last_message_preview)
        ->toBe(Preview::IMAGE.' sunset from the roof');
});

it('rejects an edit naming a different attachment, leaving the original bound', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $bound = Media::attachment($raviId);
    $other = Media::attachment($raviId);

    $id = (int) Media::send($ravi, $cid, $bound->id, d: ['body' => 'sunset'])
        ->assertStatus(201)->json('d.message_id');

    $revBefore = (int) DB::table('conversations')->find($cid)->last_rev;

    $this->withToken($ravi)->patchJson("/api/v1/messages/{$id}", [
        'd' => ['body' => 'swapped', 'attachment_id' => $other->id],
    ])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.attachment_id', ['immutable']);

    $message = DB::table('messages')->find($id);

    expect($message->body)->toBe('sunset')
        ->and($message->edited_at)->toBeNull()
        ->and((int) DB::table('attachments')->find($bound->id)->message_id)->toBe($id)
        ->and(DB::table('attachments')->find($other->id)->message_id)->toBeNull()
        // Rejected before the transaction: no rev was allocated and rolled back.
        ->and((int) DB::table('conversations')->find($cid)->last_rev)->toBe($revBefore);
});

it('accepts an edit that names the attachment already bound to the message', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);
    $id = (int) Media::send($ravi, $cid, $attachment->id)->assertStatus(201)->json('d.message_id');

    // Naming the bound one is a no-op restatement, not an attempted swap.
    $this->withToken($ravi)->patchJson("/api/v1/messages/{$id}", [
        'd' => ['body' => 'a caption at last', 'attachment_id' => $attachment->id],
    ])->assertOk();

    expect(DB::table('messages')->find($id)->body)->toBe('a caption at last');
});

it('rejects an edit of a voice message inside the window, indistinguishably', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $voice = Media::attachment($raviId, 'voice');
    $id = (int) Media::send($ravi, $cid, $voice->id, type: 'voice')
        ->assertStatus(201)->json('d.message_id');

    $revBefore = (int) DB::table('conversations')->find($cid)->last_rev;

    $refused = $this->withToken($ravi)
        ->patchJson("/api/v1/messages/{$id}", ['d' => ['body' => 'a caption']])
        ->assertStatus(404)
        ->getContent();

    // Identical to the 404 for a message that does not exist: this check runs before the
    // guarded write authorises, so anything else would tell any authenticated user that an id
    // they cannot edit names a voice note.
    $absent = $this->withToken($ravi)
        ->patchJson('/api/v1/messages/999999', ['d' => ['body' => 'a caption']])
        ->assertStatus(404)
        ->getContent();

    $message = DB::table('messages')->find($id);

    expect($refused)->toBe($absent)
        ->and($message->edited_at)->toBeNull()
        ->and($message->body)->toBeNull()
        ->and((int) DB::table('conversations')->find($cid)->last_rev)->toBe($revBefore);
});

it('accepts clearing a media caption, setting edited_at and restoring the bare marker', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);
    $id = (int) Media::send($ravi, $cid, $attachment->id, d: ['body' => 'sunset'])
        ->assertStatus(201)->json('d.message_id');

    $response = $this->withToken($ravi)
        ->patchJson("/api/v1/messages/{$id}", ['d' => ['body' => '']])
        ->assertOk();

    $message = DB::table('messages')->find($id);

    expect($message->body)->toBeNull()
        ->and($message->edited_at)->not->toBeNull()
        ->and($response->json('d.body'))->toBeNull()
        // It renders exactly as one sent with no caption does.
        ->and(DB::table('conversations')->find($cid)->last_message_preview)->toBe(Preview::IMAGE)
        ->and((int) DB::table('attachments')->find($attachment->id)->message_id)->toBe($id);
});

it('still rejects an empty body on a text message, so the clear is a media rule and not a hole', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'hey')->json('d.message_id');

    $this->withToken($ravi)->patchJson("/api/v1/messages/{$id}", ['d' => ['body' => '']])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');

    expect(DB::table('messages')->find($id)->body)->toBe('hey');
});

it('tombstones a media message without making any storage call', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $disk = Storage::fake(config('skein.media.disk'));

    $attachment = Media::attachment($raviId);
    $disk->put((string) $attachment->storage_key, 'original bytes');
    $disk->put((string) $attachment->thumb_key, 'thumbnail bytes');

    send($ravi, $cid, 'keeper')->assertStatus(201);
    $id = (int) Media::send($ravi, $cid, $attachment->id, d: ['body' => 'sunset'])
        ->assertStatus(201)->json('d.message_id');

    $this->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    $message = DB::table('messages')->find($id);
    $row = DB::table('attachments')->find($attachment->id);

    expect($message->deleted_at)->not->toBeNull()
        // The caption is cleared and the row keeps its seq.
        ->and($message->body)->toBeNull()
        ->and((int) $message->seq)->toBe(2)
        ->and($disk->exists((string) $attachment->storage_key))->toBeTrue()
        ->and($disk->exists((string) $attachment->thumb_key))->toBeTrue()
        // The attachment row remains, and remains bound, so the eviction path retains
        // something to act on.
        ->and((int) $row->message_id)->toBe($id)
        ->and($row->storage_key)->not->toBeNull()
        ->and($row->evicted_at)->toBeNull();

    // The deletion marker, not the kind marker, and no part of the caption.
    $preview = (string) DB::table('conversations')->find($cid)->last_message_preview;

    expect($preview)->toBe(Preview::DELETED)
        ->and($preview)->not->toContain('sunset');
});

it('refuses the original and the thumbnail a second after the delete commits, for every participant', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    $disk = Storage::fake(config('skein.media.disk'));
    // Off, so a success is bytes rather than a header handed to an nginx that is not there --
    // otherwise "it worked, then it did not" proves nothing.
    config(['skein.media.accel' => false]);

    $attachment = Media::attachment($raviId);
    Download::place($attachment, 'original bytes');

    $id = (int) Media::send($ravi, $cid, $attachment->id, d: ['body' => 'sunset'])
        ->assertStatus(201)->json('d.message_id');

    expect((string) Download::original($asha, $attachment->id)->assertOk()->streamedContent())
        ->toBe('original bytes');
    Download::thumb($asha, $attachment->id)->assertOk();

    $this->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    $this->travel(1)->second();

    foreach ([$ravi, $asha] as $token) {
        Download::original($token, $attachment->id)->assertNotFound()
            ->assertJsonPath('error.code', 'attachment_not_found');
        Download::thumb($token, $attachment->id)->assertNotFound()
            ->assertJsonPath('error.code', 'attachment_not_found');
    }

    expect($disk->exists((string) $attachment->storage_key))->toBeTrue()
        ->and($disk->exists((string) $attachment->thumb_key))->toBeTrue();
});

it('serialises a tombstoned media row with no attachment object', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);
    $id = (int) Media::send($ravi, $cid, $attachment->id, d: ['body' => 'sunset'])
        ->assertStatus(201)->json('d.message_id');

    $this->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    // MessageSerialiser::COLUMNS, not a fourth hand-written list.
    $columns = MessageSerialiser::COLUMNS;

    $row = DB::selectOne(<<<SQL
        SELECT {$columns} FROM messages WHERE id = :id
    SQL, ['id' => $id]);

    $serialised = MessageSerialiser::one($row);

    // It is presented as an ordinary tombstone rather than as a media bubble with nothing
    // behind it.
    expect($serialised)->not->toHaveKey('attachment')
        ->and($serialised['body'])->toBeNull()
        ->and($serialised['deleted_at'])->not->toBeNull()
        ->and($serialised['type'])->toBe('media');
});

it('leaves the preview alone when the deleted media message is not the newest', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $id = (int) Media::send($ravi, $cid, Media::attachment($raviId)->id, d: ['body' => 'sunset'])
        ->assertStatus(201)->json('d.message_id');

    send($ravi, $cid, 'newer')->assertStatus(201);

    $this->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    expect(DB::table('conversations')->find($cid)->last_message_preview)->toBe('newer');
});
