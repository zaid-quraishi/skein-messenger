<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

/* Polls: the send path and its refusals */

it('creates an ordinary message row carrying a poll sidecar', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $response = pollSend($ravi, $cid, 'Chai or coffee?', ['Chai', 'Coffee', 'Neither']);

    $response->assertCreated();

    $id = (int) $response->json('d.message_id');

    // The message half: a poll occupies a `seq` and is `type=poll` with the question as its
    // ordinary body. Nothing here is poll-shaped.
    $row = DB::selectOne('SELECT type, body, seq, rev FROM messages WHERE id = ?', [$id]);

    expect($row->type)->toBe('poll')
        ->and($row->body)->toBe('Chai or coffee?')
        ->and((int) $row->seq)->toBeGreaterThan(0);

    // The sidecar half.
    $poll = DB::selectOne('SELECT options, multi, closed_at FROM polls WHERE message_id = ?', [$id]);

    expect(json_decode((string) $poll->options, true))->toBe(['Chai', 'Coffee', 'Neither'])
        ->and($poll->multi)->toBeFalsy()
        ->and($poll->closed_at)->toBeNull();
});

it('carries the poll to a reader with every option and no votes yet', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Chai or coffee?')->json('d.message_id');

    $message = pollMessage($asha, $cid, $id);

    expect($message)->not->toBeNull()
        ->and($message['type'])->toBe('poll')
        ->and($message['body'])->toBe('Chai or coffee?')
        ->and($message['poll']['multi'])->toBeFalse()
        ->and($message['poll']['closed_at'])->toBeNull()
        ->and($message['poll']['options'])->toBe([
            ['label' => 'Chai', 'voters' => []],
            ['label' => 'Coffee', 'voters' => []],
        ]);
});

it('omits the poll key entirely from a message that is not a poll', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'just text')->json('d.message_id');

    // Absent, not null -- the shape every other sibling on this wire uses.
    expect(pollMessage($asha, $cid, $id))->not->toHaveKey('poll');
});

it('deduplicates a replayed poll send without creating a second poll', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $clientId = (string) Str::uuid();

    $first = pollSend($ravi, $cid, 'Chai or coffee?', clientId: $clientId);
    $second = pollSend($ravi, $cid, 'Chai or coffee?', clientId: $clientId);

    $first->assertCreated();
    $second->assertOk();

    expect($second->json('d.message_id'))->toBe($first->json('d.message_id'))
        ->and((int) DB::scalar('SELECT count(*) FROM polls'))->toBe(1);
});

it('stores a multi-select poll as multi', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) pollSend($ravi, $cid, 'Which do you drink?', ['Chai', 'Coffee'], ['multi' => true])
        ->json('d.message_id');

    expect(DB::scalar('SELECT multi FROM polls WHERE message_id = ?', [$id]))->toBeTruthy();
});

/*
 * The refusals. Each one is a 422 that consumes no `seq` and leaves no row -- the same
 * guarantee a refused media send makes, which is what "the payload is validated inside the
 * transaction's rollback window" buys.
 */

it('refuses a poll with one option', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    pollSend($ravi, $cid, 'Chai?', ['Chai'])
        ->assertStatus(422)
        ->assertJsonPath('error.fields', ['poll.options' => ['too_few']]);

    expect((int) DB::scalar('SELECT count(*) FROM polls'))->toBe(0);
});

it('refuses a poll with thirteen options', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $options = array_map(static fn (int $i) => "Option {$i}", range(1, 13));

    pollSend($ravi, $cid, 'Too many?', $options)
        ->assertStatus(422)
        ->assertJsonPath('error.fields', ['poll.options' => ['too_many']]);
});

it('refuses two options that normalise to the same string', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    // Trailing whitespace is normalised away, so these collide the way a reader would expect
    // them to -- which is the point of comparing after normalising.
    pollSend($ravi, $cid, 'Chai or chai?', ['Chai', 'Chai  '])
        ->assertStatus(422)
        ->assertJsonPath('error.fields', ['poll.options' => ['duplicate']]);
});

it('refuses a blank option', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    pollSend($ravi, $cid, 'Chai or nothing?', ['Chai', '   '])
        ->assertStatus(422)
        ->assertJsonPath('error.fields', ['poll.options' => ['blank']]);
});

it('refuses an option longer than a label', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    pollSend($ravi, $cid, 'Long?', ['Chai', str_repeat('a', 101)])
        ->assertStatus(422)
        ->assertJsonPath('error.fields', ['poll.options' => ['too_long']]);
});

it('refuses a poll with no question', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    // The question is the ordinary `body`, and a poll is the one type that requires it -- a
    // list of options with no subject is not a poll.
    pollSend($ravi, $cid, '   ')
        ->assertStatus(422)
        ->assertJsonPath('error.fields.body.0', 'required');
});

it('refuses a poll type carrying no poll payload at all', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    pollSend($ravi, $cid, 'Chai?', null)
        ->assertStatus(422)
        ->assertJsonPath('error.fields', ['poll.options' => ['required']]);
});

it('refuses a poll naming an attachment', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    test()->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/messages", [
        'v' => 1,
        't' => 'msg.send',
        'client_id' => (string) Str::uuid(),
        'cid' => (string) $cid,
        'd' => [
            'type' => 'poll',
            'body' => 'Chai?',
            'poll' => ['options' => ['Chai', 'Coffee']],
            'attachment_id' => 1,
        ],
    ])->assertStatus(422)->assertJsonPath('error.fields.attachment_id.0', 'not_permitted');
});

it('still refuses an unknown type after three new ones were admitted', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    // The DB CHECK now admits `contact` and `location`, which the application does not yet
    // accept -- "shapes we ever store" is deliberately wider than "shapes we accept today",
    // and this asserts the gap is enforced.
    foreach (['hologram', 'contact', 'location', 'system', 'call'] as $type) {
        test()->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/messages", [
            'v' => 1,
            't' => 'msg.send',
            'client_id' => (string) Str::uuid(),
            'cid' => (string) $cid,
            'd' => ['type' => $type, 'body' => 'hi'],
        ])->assertStatus(422);
    }

    expect((int) DB::scalar("SELECT count(*) FROM messages WHERE type NOT IN ('text','system')"))->toBe(0);
});
