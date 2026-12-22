<?php

declare(strict_types=1);

use App\Actions\Conversations\EnsureSavedMessages;
use App\Actions\Conversations\RemoveMember;
use App\Actions\Watermarks\AdvanceDelivered;
use App\Actions\Watermarks\AdvanceRead;
use Illuminate\Support\Facades\DB;
use Illuminate\Testing\TestResponse;

/** `GET /messages/{id}/receipts`. */
function receipts(string $token, mixed $messageId): TestResponse
{
    return test()->withToken($token)->getJson("/api/v1/messages/{$messageId}/receipts");
}

/**
 * A four-member group holding twenty-one seqs, with a message from the creator at a middle one
 * and every recipient still on the floor.
 *
 * `createGroup` mints `group_created` at seq 1 and advances the CREATOR's watermarks to it, so
 * the three recipients are the only members at zero -- which is what makes each configuration
 * below a statement about recipients rather than about the sender.
 *
 * @return array{ravi: string, asha: string, ids: array<string, int>, cid: int, message: int, seq: int, last: int}
 */
function receiptsGroup(): array
{
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['user' => $kiranUser] = signIn('kiran@example.com', 'kiran_s');
    ['user' => $meeraUser] = signIn('meera@example.com', 'meera_p');

    $cid = (int) createGroup($ravi, ['asha', 'kiran_s', 'meera_p'])
        ->assertStatus(201)->json('conversation.id');

    $message = 0;
    $seq = 0;
    $last = 0;

    foreach (range(1, 20) as $i) {
        $ack = send($ravi, $cid, "m{$i}")->assertStatus(201);

        if ($i === 5) {
            $message = (int) $ack->json('d.message_id');
            $seq = (int) $ack->json('d.seq');
        }

        $last = (int) $ack->json('d.seq');
    }

    return [
        'ravi' => $ravi,
        'asha' => $asha,
        'ids' => [
            'asha' => (int) $ashaUser->id,
            'kiran' => (int) $kiranUser->id,
            'meera' => (int) $meeraUser->id,
        ],
        'cid' => $cid,
        'message' => $message,
        'seq' => $seq,
        'last' => $last,
    ];
}

/**
 * The report keyed by user id, so an assertion names a member rather than a position in a
 * list.
 *
 * @return array<int, array<string, mixed>>
 */
function receiptsByUser(string $token, int $messageId): array
{
    $rows = receipts($token, $messageId)->assertOk()->json('recipients');

    return array_column($rows, null, 'user_id');
}

/**
 * The aggregate tick a client draws above the same message, taken from the conversation delta
 * -- the actual wire carrier of `min_read_seq` and `min_delivered_seq`, not a re-derivation of
 * it inside the test.
 *
 * @return array{delivered: bool, read: bool}
 */
function receiptsTick(string $token, int $cid, int $seq): array
{
    $conversation = conversationIn(delta($token), $cid);

    expect($conversation)->not->toBeNull('the conversation was not in the delta, so this asserted nothing');

    return [
        'delivered' => (int) $conversation['min_delivered_seq'] >= $seq,
        'read' => (int) $conversation['min_read_seq'] >= $seq,
    ];
}

/**
 * The same two facts as the report sees them: delivered to ALL and read by ALL.
 *
 * @param  array<int, array<string, mixed>>  $report
 * @return array{delivered: bool, read: bool}
 */
function receiptsAggregate(array $report): array
{
    $all = fn (string $field): bool => array_reduce(
        $report,
        static fn (bool $carry, array $row): bool => $carry && $row[$field] === true,
        true,
    );

    return ['delivered' => $all('delivered'), 'read' => $all('read')];
}

/**
 * Every row count in the schema, keyed by table. Comparing this value compares the TABLE LIST
 * as well as the rows in it, so a per-message state table coming into existence fails as
 * loudly as a row being written into one.
 *
 * @return array<string, int>
 */
function receiptsRowCounts(): array
{
    $tables = DB::select(<<<'SQL'
        SELECT table_name AS name
          FROM information_schema.tables
         WHERE table_schema = 'public' AND table_type = 'BASE TABLE'
         ORDER BY table_name
    SQL);

    $counts = [];

    foreach ($tables as $table) {
        $counts[$table->name] = (int) DB::table($table->name)->count();
    }

    return $counts;
}

it('reports each recipient exactly as the comparison against seq predicts', function () {
    ['ravi' => $ravi, 'ids' => $ids, 'cid' => $cid, 'message' => $message, 'seq' => $seq, 'last' => $last] = receiptsGroup();

    app(AdvanceRead::class)->handle($cid, $ids['asha'], $last);
    app(AdvanceDelivered::class)->handle($cid, $ids['kiran'], $last);
    app(AdvanceRead::class)->handle($cid, $ids['kiran'], $seq - 2);
    app(AdvanceDelivered::class)->handle($cid, $ids['meera'], $seq - 3);

    $report = receiptsByUser($ravi, $message);

    expect($report[$ids['asha']]['delivered'])->toBeTrue()
        ->and($report[$ids['asha']]['read'])->toBeTrue()
        ->and($report[$ids['asha']]['read_at'])->toMatch('/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$/')
        ->and($report[$ids['kiran']]['delivered'])->toBeTrue()
        ->and($report[$ids['kiran']]['read'])->toBeFalse()
        // Not merely absent: null, because `read_at` is the "seen at" of a read that has not
        // happened.
        ->and($report[$ids['kiran']]['read_at'])->toBeNull()
        ->and($report[$ids['meera']]['delivered'])->toBeFalse()
        ->and($report[$ids['meera']]['read'])->toBeFalse()
        ->and($report[$ids['meera']]['read_at'])->toBeNull();
});

it('excludes the sender from their own report', function () {
    ['ravi' => $ravi, 'ids' => $ids, 'cid' => $cid, 'message' => $message, 'last' => $last] = receiptsGroup();

    app(AdvanceRead::class)->handle($cid, $ids['asha'], $last);

    $report = receiptsByUser($ravi, $message);

    $sender = (int) DB::table('messages')->where('id', $message)->value('sender_id');

    // Three other members, and the sender is not one of the rows -- a sender has read their
    // own message by construction, so including them would make every list one row longer for
    // no information.
    expect(array_keys($report))->toHaveCount(3)
        ->and($report)->not->toHaveKey($sender)
        ->and(array_keys($report))->toEqualCanonicalizing(array_values($ids));
});

it('agrees with the aggregate tick in every configuration, including the lagging member', function () {
    ['ravi' => $ravi, 'ids' => $ids, 'cid' => $cid, 'message' => $message, 'seq' => $seq, 'last' => $last] = receiptsGroup();

    $agree = function (string $note) use ($ravi, $cid, $message, $seq): void {
        $report = receiptsByUser($ravi, $message);

        expect(receiptsAggregate($report))->toBe(receiptsTick($ravi, $cid, $seq), $note);
    };

    // Nobody has anything yet: neither tick, and no recipient reported either.
    $agree('cold');

    app(AdvanceRead::class)->handle($cid, $ids['asha'], $last);
    $agree('one member fully caught up');

    app(AdvanceRead::class)->handle($cid, $ids['kiran'], $last);
    app(AdvanceDelivered::class)->handle($cid, $ids['meera'], $seq - 3);
    $agree('one member lagging below the message');

    expect(receiptsTick($ravi, $cid, $seq))->toBe(['delivered' => false, 'read' => false]);

    // The straggler crosses on delivery only: delivered to all, read by all not yet, on both
    // presentations.
    app(AdvanceDelivered::class)->handle($cid, $ids['meera'], $last);
    $agree('the straggler is delivered but has not read');

    expect(receiptsTick($ravi, $cid, $seq))->toBe(['delivered' => true, 'read' => false]);

    app(AdvanceRead::class)->handle($cid, $ids['meera'], $last);
    $agree('everybody has read it');

    expect(receiptsTick($ravi, $cid, $seq))->toBe(['delivered' => true, 'read' => true]);
});

it('drops a member who leaves and recomputes the tick to match', function () {
    ['ravi' => $ravi, 'ids' => $ids, 'cid' => $cid, 'message' => $message, 'seq' => $seq, 'last' => $last] = receiptsGroup();

    app(AdvanceRead::class)->handle($cid, $ids['asha'], $last);
    app(AdvanceRead::class)->handle($cid, $ids['kiran'], $last);
    // The one member holding both minima below the message.
    app(AdvanceDelivered::class)->handle($cid, $ids['meera'], $seq - 3);

    expect(receiptsByUser($ravi, $message))->toHaveKey($ids['meera'])
        ->and(receiptsTick($ravi, $cid, $seq))->toBe(['delivered' => false, 'read' => false]);

    // Through the real membership transaction: the creator is the admin.
    $admin = (int) DB::table('participants')->where('conversation_id', $cid)
        ->where('role', 'admin')->value('user_id');

    app(RemoveMember::class)->handle($cid, $admin, $ids['meera']);

    $report = receiptsByUser($ravi, $message);

    /*
     * Gone from the report, and the tick jumps in the same breath. The two exclusions are one
     * pair: if the sheet kept a departed member the tick had already dropped, the message
     * would read as unread beside a sheet saying everyone had read it.
     */
    expect($report)->not->toHaveKey($ids['meera'])
        ->and(array_keys($report))->toEqualCanonicalizing([$ids['asha'], $ids['kiran']])
        ->and(receiptsAggregate($report))->toBe(['delivered' => true, 'read' => true])
        ->and(receiptsTick($ravi, $cid, $seq))->toBe(['delivered' => true, 'read' => true]);
});

it('refuses another user\'s message, a stranger and a nonexistent id identically', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ids' => $ids, 'cid' => $cid, 'message' => $message, 'last' => $last] = receiptsGroup();

    ['token' => $outsider] = signIn('mallory@example.com', 'mallory_v');

    app(AdvanceRead::class)->handle($cid, $ids['asha'], $last);

    // A participant of the same conversation, asking about a message they did not send.
    $notMine = receipts($asha, $message)->assertNotFound();
    // Somebody with no relationship to the conversation at all.
    $stranger = receipts($outsider, $message)->assertNotFound();
    // An identifier matching nothing.
    $noSuchThing = receipts($asha, 999999)->assertNotFound();

    /*
     * Diffed against each other rather than asserted against a literal three times: the
     * property is that the three are the same response, and three assertions of one string
     * would still pass if all three drifted together.
     */
    expect($notMine->getContent())->toBe($stranger->getContent())
        ->and($stranger->getContent())->toBe($noSuchThing->getContent())
        ->and($notMine->status())->toBe($stranger->status())
        ->and($stranger->status())->toBe($noSuchThing->status());

    // And neither refusal names anybody, so it cannot be read as a membership or a readership
    // oracle.
    foreach ($ids as $id) {
        expect($notMine->getContent())->not->toContain((string) $id);
    }

    // A non-numeric identifier reaches the same refusal rather than a 500.
    expect(receipts($asha, 'abc')->assertNotFound()->getContent())->toBe($noSuchThing->getContent());
});

it('writes nothing and brings no table into existence, however often it is asked', function () {
    ['ravi' => $ravi, 'ids' => $ids, 'cid' => $cid, 'message' => $message, 'seq' => $seq, 'last' => $last] = receiptsGroup();

    app(AdvanceRead::class)->handle($cid, $ids['asha'], $last);
    app(AdvanceDelivered::class)->handle($cid, $ids['kiran'], $seq);

    $rowsBefore = receiptsRowCounts();
    $conversationBefore = (array) DB::table('conversations')->find($cid);
    $messageBefore = (array) DB::table('messages')->find($message);
    $watermarksBefore = DB::table('participants')->where('conversation_id', $cid)
        ->orderBy('user_id')->get()->map(fn ($row): array => (array) $row)->all();

    receipts($ravi, $message)->assertOk();
    receipts($ravi, $message)->assertOk();
    receipts($ravi, $message)->assertOk();

    /*
     * No row anywhere -- and because the comparison is keyed by table name, no new TABLE
     * either.
     */
    expect(receiptsRowCounts())->toBe($rowsBefore)
        // `rev` explicitly, because a read that allocated one would re-deliver this message to
        // every participant's device to record a request none of them made.
        ->and((array) DB::table('messages')->find($message))->toBe($messageBefore)
        ->and((array) DB::table('conversations')->find($cid))->toBe($conversationBefore)
        ->and(DB::table('participants')->where('conversation_id', $cid)
            ->orderBy('user_id')->get()->map(fn ($row): array => (array) $row)->all())
        ->toBe($watermarksBefore);

    /*
     * The structural half of the same claim: `participants` is still the only table in the
     * schema that records a read or delivery position. This is the participants migration's
     * "`message_states` does not exist and must never be reintroduced" asserted against the
     * catalogue instead of trusted.
     */
    $stateTables = DB::select(<<<'SQL'
        SELECT DISTINCT table_name AS name
          FROM information_schema.columns
         WHERE table_schema = 'public'
           AND column_name IN ('last_read_seq', 'last_delivered_seq')
         ORDER BY name
    SQL);

    expect(array_map(fn (object $row): string => $row->name, $stateTables))->toBe(['participants']);
});

it('returns no raw watermark, only values relative to the message', function () {
    ['ravi' => $ravi, 'ids' => $ids, 'cid' => $cid, 'message' => $message, 'seq' => $seq, 'last' => $last] = receiptsGroup();

    /*
     * Two members on the same side of the message with DIFFERENT watermarks -- one far past
     * it, one a single seq past it -- and two more on the other side of it likewise. If any
     * raw position leaked into the report the two rows in each pair could not come out
     * identical.
     */
    app(AdvanceDelivered::class)->handle($cid, $ids['asha'], $last);
    app(AdvanceDelivered::class)->handle($cid, $ids['kiran'], $seq);
    app(AdvanceDelivered::class)->handle($cid, $ids['meera'], $seq - 1);

    $response = receipts($ravi, $message)->assertOk();
    $report = array_column($response->json('recipients'), null, 'user_id');

    $withoutIdentity = function (array $row): array {
        unset($row['user_id']);

        return $row;
    };

    expect($withoutIdentity($report[$ids['asha']]))->toBe($withoutIdentity($report[$ids['kiran']]));

    // Four keys, and exactly these four.
    foreach ($report as $row) {
        expect(array_keys($row))->toBe(['user_id', 'delivered', 'read', 'read_at']);
    }

    expect(array_keys($response->json()))->toBe(['recipients']);

    /* And no watermark field by name. */
    foreach (['last_read_seq', 'last_delivered_seq', 'last_read_at', 'last_delivered_at', 'delivered_at', 'seq', 'unread'] as $field) {
        expect($response->getContent())->not->toContain($field);
    }
});

it('reports an empty recipient list rather than refusing a message with nobody left to read it', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    // Saved Messages is a real DM with exactly one participant row, so it is the cheapest case
    // of "your own message, no recipients" -- which must be an empty report and NOT the 404 an
    // inner join would have produced.
    $saved = (int) app(EnsureSavedMessages::class)->handle((int) $raviUser->id)->id;

    $message = (int) send($ravi, $saved, 'a note to myself')->assertStatus(201)->json('d.message_id');

    expect(receipts($ravi, $message)->assertOk()->json())->toBe(['recipients' => []]);
});
