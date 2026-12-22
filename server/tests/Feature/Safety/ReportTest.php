<?php

declare(strict_types=1);

use App\Actions\Safety\FileReport;
use App\Support\EventLog;
use App\Support\Scrub;
use App\Support\SentryScrubber;
use Illuminate\Support\Facades\Artisan;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Route;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;
use Sentry\Event as SentryEvent;
use Tests\Support\Sweeps;

/** @param array<string, mixed> $payload */
function rptFile(string $token, array $payload): TestResponse
{
    return test()->withToken($token)->postJson('/api/v1/reports', $payload);
}

/** A string no other part of the system could produce by accident. */
function rptSentinel(): string
{
    return 'SENTINEL-'.Str::upper(Str::random(24)).'-LEAK';
}

/** @return list<array<string, mixed>> */
function rptRows(): array
{
    return DB::table('reports')->orderBy('id')->get()->map(fn ($row): array => (array) $row)->all();
}

it('files a report on a message, storing the ids and the reason and no word of what was said', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $body = rptSentinel();
    $messageId = (int) send($asha, $cid, $body)->assertStatus(201)->json('d.message_id');

    $response = null;

    $written = Sweeps::logDuring(function () use ($ravi, $ashaId, $cid, $messageId, &$response) {
        $response = rptFile($ravi, [
            'reported_user_id' => $ashaId,
            'conversation_id' => $cid,
            'message_id' => $messageId,
            'reason' => 'spam',
            'note' => 'keeps sending me links',
        ])->assertStatus(201);
    });

    $reportId = (int) $response->json('report_id');

    expect($reportId)->toBeGreaterThan(0);

    $rows = rptRows();

    expect($rows)->toHaveCount(1);

    $row = $rows[0];

    expect((int) $row['id'])->toBe($reportId)
        ->and((int) $row['reporter_id'])->toBe($raviId)
        ->and((int) $row['reported_user_id'])->toBe($ashaId)
        ->and((int) $row['conversation_id'])->toBe($cid)
        ->and((int) $row['message_id'])->toBe($messageId)
        ->and($row['reason'])->toBe('spam')
        ->and($row['note'])->toBe('keeps sending me links');

    /*
     * THE ROW HOLDS THE ID AND NOT THE MESSAGE. Asserted over every column rather than by
     * naming the ones that exist today, so a future migration that added a `snapshot` column
     * would fail this test rather than pass it by not being mentioned.
     */
    expect(json_encode($row, JSON_THROW_ON_ERROR))->not->toContain($body);

    /*
     * And the log line. `report.filed` fires -- so this is an assertion about a line that was
     * written rather than about silence -- and carries exactly two keys. `note` is the one a
     * well-meaning change would add, and the assertion below is that this caller does not pass
     * it, independently of `Scrub` catching it if one ever did (the test after this one).
     */
    expect($written)->not->toBeEmpty('the run produced no log output, so this asserted nothing')
        ->and($written)->toContain('report.filed')
        ->and($written)->not->toContain($body)
        ->and($written)->not->toContain(mb_substr($body, 0, 20))
        ->and($written)->not->toContain('keeps sending me links');

    $line = collect(explode("\n", trim($written)))
        ->map(fn (string $l): array => json_decode($l, true) ?? [])
        ->first(fn (array $l): bool => ($l['message'] ?? null) === 'report.filed');

    expect($line)->not->toBeNull()
        ->and($line['context'])->toBe(['report_id' => $reportId, 'reason' => 'spam']);
});

it('scrubs a report note out of the log and out of Sentry, wherever it is carried', function () {
    /*
     * `FileReport` keeps `note` out of its own log line by not passing it, which defends the
     * carrier it controls and no other.
     */
    $pasted = rptSentinel();

    expect(Scrub::FORBIDDEN)->toContain('note');

    // The careless caller: the whole validated payload handed to the log, which is exactly how
    // a note would escape a future change to `FileReport`.
    $written = Sweeps::logDuring(function () use ($pasted) {
        EventLog::write('test.report', [
            'report_id' => 1,
            'reason' => 'harassment',
            'note' => $pasted,
            'nested' => ['note' => $pasted],
        ]);
    });

    expect($written)->toContain('test.report')
        ->and($written)->not->toContain($pasted);

    // And Sentry's request body, which no amount of care in the action reaches.
    $event = SentryScrubber::handle(tap(SentryEvent::createEvent(), function (SentryEvent $event) use ($pasted) {
        $event->setRequest([
            'url' => 'http://localhost/api/v1/reports',
            'method' => 'POST',
            'data' => ['reported_user_id' => 7, 'reason' => 'harassment', 'note' => $pasted],
        ]);
    }));

    expect(json_encode($event->getRequest(), JSON_THROW_ON_ERROR))->not->toContain($pasted)
        // The ids beside it survive: what is dropped is the free text, not the context that
        // makes a 2am triage line readable.
        ->and($event->getRequest()['data'])->toBe(['reported_user_id' => 7, 'reason' => 'harassment']);

    // `POST /problem-reports` carries the identical field and gets the identical protection
    // from the same one list -- there is no second rule to remember.
    expect(Scrub::keys(['note' => $pasted, 'app_version' => '1.4.0']))
        ->toBe(['app_version' => '1.4.0']);
});

it('answers one byte-identical 404 for every way a report can name what the reporter cannot see', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();
    ['token' => $mallory, 'user' => $malloryUser] = signIn('mallory@example.com', 'mallory_v');

    // A second conversation ravi is in, so "the message is not in the named conversation" is a
    // real mistake rather than an unreachable id.
    ['token' => $bo, 'user' => $boUser] = signIn('bo@example.com', 'bo_carter');
    $other = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $boUser->id])
        ->assertOk()->json('conversation.id');

    $mine = (int) send($ravi, $cid, 'mine')->assertStatus(201)->json('d.message_id');
    $hers = (int) send($asha, $cid, 'hers')->assertStatus(201)->json('d.message_id');
    $elsewhere = (int) send($bo, $other, 'elsewhere')->assertStatus(201)->json('d.message_id');

    $deleted = (int) send($asha, $cid, 'gone in a moment')->assertStatus(201)->json('d.message_id');
    test()->withToken($asha)->deleteJson("/api/v1/messages/{$deleted}")->assertSuccessful();

    $refusals = [
        // A conversation the reporter is not in at all.
        'not my conversation' => [
            'reported_user_id' => $raviId, 'conversation_id' => $cid, 'reason' => 'spam',
        ],
        // A conversation the reporter IS in, naming somebody who is not.
        'not in that conversation' => [
            'reported_user_id' => (int) $malloryUser->id, 'conversation_id' => $cid, 'reason' => 'spam',
        ],
        // An id naming nobody -- the oracle this endpoint must not become.
        'nobody at all' => [
            'reported_user_id' => 999_999, 'reason' => 'harassment',
        ],
        // A real stranger, sharing no conversation. Indistinguishable from the line above,
        // which is the whole point of requiring the tie.
        'a stranger' => [
            'reported_user_id' => (int) $malloryUser->id, 'reason' => 'harassment',
        ],
        // A message in a conversation other than the one named.
        'a message from elsewhere' => [
            'reported_user_id' => $ashaId, 'conversation_id' => $cid,
            'message_id' => $elsewhere, 'reason' => 'spam',
        ],
        // A real message in the right conversation that the reported user did not write. The
        // row would name the wrong person, so it is not written.
        'a message they did not send' => [
            'reported_user_id' => $ashaId, 'conversation_id' => $cid,
            'message_id' => $mine, 'reason' => 'spam',
        ],
        // Yourself. `reports_not_self` makes it unrepresentable; this keeps the constraint
        // from being the thing that says no, which would be a 500.
        'yourself' => [
            'reported_user_id' => $raviId, 'conversation_id' => $cid, 'reason' => 'other',
        ],
    ];

    $bodies = [];

    foreach ($refusals as $name => $payload) {
        $token = $name === 'not my conversation' ? $mallory : $ravi;

        $bodies[$name] = rptFile($token, $payload)->assertNotFound()->json();
    }

    $first = $bodies['not my conversation'];

    expect($first['error']['code'])->toBe('not_found');

    foreach ($bodies as $name => $body) {
        expect($body)->toBe($first, "{$name} answered a distinguishable refusal");
    }

    // Seven refusals and not one row. The predicate refuses the write, it does not write and
    // then hide it.
    expect(rptRows())->toBe([]);

    // The control: the one payload that is true in every part succeeds, so the seven above are
    // refusals rather than an endpoint that refuses everything.
    rptFile($ravi, [
        'reported_user_id' => $ashaId,
        'conversation_id' => $cid,
        'message_id' => $hers,
        'reason' => 'spam',
    ])->assertStatus(201);

    rptFile($ravi, [
        'reported_user_id' => $ashaId,
        'conversation_id' => $cid,
        'message_id' => $deleted,
        'reason' => 'spam',
    ])->assertStatus(201);

    expect(rptRows())->toHaveCount(2)
        ->and((int) rptRows()[1]['message_id'])->toBe($deleted);

    // The tombstone really is one: the report points at a message whose body is already gone,
    // which is the whole reason it had to be reportable.
    expect(DB::table('messages')->where('id', $deleted)->value('deleted_at'))->not->toBeNull();
});

it('refuses a reason outside the closed set, and a note over five hundred characters', function () {
    ['ravi' => $ravi, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $base = ['reported_user_id' => $ashaId, 'conversation_id' => $cid];

    rptFile($ravi, $base + ['reason' => 'i_do_not_like_them'])
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.reason', ['unsupported']);

    rptFile($ravi, $base + ['reason' => 'spam', 'note' => str_repeat('a', 501)])
        ->assertStatus(422)
        ->assertJsonPath('error.fields.note', ['too_long']);

    expect(rptRows())->toBe([]);

    // 500 exactly is inside the bound, and the count is in CHARACTERS on both sides --
    // `char_length` in the CHECK, `mb_strlen` in the action -- so a note of 500 Devanagari
    // characters is 1,500 bytes and still accepted.
    rptFile($ravi, $base + ['reason' => 'other', 'note' => str_repeat('क', 500)])
        ->assertStatus(201);

    foreach (FileReport::REASONS as $reason) {
        rptFile($ravi, $base + ['reason' => $reason])->assertStatus(201);
    }

    expect(rptRows())->toHaveCount(1 + count(FileReport::REASONS));
});

it('keeps the closed set in step with the CHECK constraint that enforces it', function () {
    /*
     * THE TRIPWIRE. `FileReport::REASONS` is grown by hand and so is `reports_reason_check`;
     * this is what stops one moving without the other. A reason added to the PHP set alone
     * would be accepted by the action and then raise a Postgres 23514 -- rendered as `500
     * server_error`, which the envelope classifies as RETRYABLE, so a client outbox would
     * retry a permanently malformed report forever.
     */
    $definition = (string) DB::scalar(<<<'SQL'
        SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'reports_reason_check'
    SQL);

    expect($definition)->not->toBe('');

    preg_match_all("/'([a-z_]+)'/", $definition, $matches);

    $inSchema = array_values(array_unique($matches[1]));

    sort($inSchema);

    $inPhp = FileReport::REASONS;

    sort($inPhp);

    expect($inSchema)->toBe($inPhp)
        ->and(FileReport::REASONS)->toHaveCount(3);
});

it('lets the recipient of a message request report the stranger without accepting it', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = requestPair();

    $messageId = (int) send($ravi, $cid, 'hello beautiful')->assertStatus(201)->json('d.message_id');

    rptFile($asha, [
        'reported_user_id' => $raviId,
        'conversation_id' => $cid,
        'message_id' => $messageId,
        'reason' => 'harassment',
    ])->assertStatus(201);

    expect(rptRows())->toHaveCount(1)
        ->and((int) rptRows()[0]['reported_user_id'])->toBe($raviId)
        // Reporting is not accepting: the conversation is still a request.
        ->and(DB::scalar(
            'SELECT accepted_at FROM participants WHERE conversation_id = ? AND user_id = ?',
            [$cid, $ashaId],
        ))->toBeNull();
});

it('reports a group member from the group they share, and still reports them after they leave', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $group = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    $abusive = (int) send($asha, $group, 'you people are worthless')->assertStatus(201)->json('d.message_id');

    rptFile($ravi, [
        'reported_user_id' => (int) $ashaUser->id,
        'conversation_id' => $group,
        'reason' => 'harassment',
        'note' => 'abusive in the group',
    ])->assertStatus(201);

    expect(rptRows())->toHaveCount(1)
        ->and((int) rptRows()[0]['conversation_id'])->toBe($group)
        ->and(rptRows()[0]['message_id'])->toBeNull();

    test()->withToken($asha)->deleteJson("/api/v1/conversations/{$group}/participants/me")->assertSuccessful();

    expect(DB::table('participants')->where('conversation_id', $group)
        ->where('user_id', (int) $ashaUser->id)->value('left_at'))->not->toBeNull();

    rptFile($ravi, [
        'reported_user_id' => (int) $ashaUser->id,
        'conversation_id' => $group,
        'message_id' => $abusive,
        'reason' => 'harassment',
    ])->assertStatus(201);

    // The bare user report survives departure too -- the shared row IS the tie, whether or not
    // it is still live.
    rptFile($ravi, [
        'reported_user_id' => (int) $ashaUser->id,
        'conversation_id' => $group,
        'reason' => 'harassment',
    ])->assertStatus(201);

    expect(rptRows())->toHaveCount(3)
        ->and((int) rptRows()[1]['message_id'])->toBe($abusive);

    // And the oracle stays shut: a user ravi has never shared anything with is still refused,
    // so what moved is the departure case and nothing else.
    ['user' => $malloryUser] = signIn('mallory@example.com', 'mallory_v');

    rptFile($ravi, [
        'reported_user_id' => (int) $malloryUser->id,
        'reason' => 'harassment',
    ])->assertNotFound();
});

it('refuses a message named without its conversation, as a payload error rather than a 404', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $messageId = (int) send($asha, $cid, 'hey')->assertStatus(201)->json('d.message_id');

    /*
     * 422 and not the 404 above, deliberately: this refusal is about the shape of the caller's
     * OWN payload -- a message is named inside its conversation -- and discloses nothing about
     * what exists. Folding it into the 404 would hide a client defect inside the refusal that
     * means "not for you".
     */
    rptFile($ravi, [
        'reported_user_id' => $ashaId,
        'message_id' => $messageId,
        'reason' => 'spam',
    ])->assertStatus(422)->assertJsonPath('error.code', 'validation_failed');

    expect(rptRows())->toBe([]);
});

it('throttles reports at ten an hour on a bucket of their own', function () {
    ['ravi' => $ravi, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    // Its OWN bucket, and exactly one of them. The blanket `throttle:api` is prepended to the
    // api group in bootstrap/app.php rather than named on the route, so it is deliberately not
    // in this list -- what is asserted here is that reporting does not merely ride the blanket
    // allowance.
    expect(array_values(array_filter(
        Route::getRoutes()->getByName('reports.store')->gatherMiddleware(),
        fn ($m): bool => is_string($m) && str_starts_with($m, 'throttle:'),
    )))->toBe(['throttle:report']);

    $payload = ['reported_user_id' => $ashaId, 'conversation_id' => $cid, 'reason' => 'spam'];

    // Ten SUCCEED, so what the eleventh proves is this bucket rather than
    // `ThrottleClientErrors`, which terminates a device at sixty 4xx.
    for ($i = 0; $i < 10; $i++) {
        rptFile($ravi, $payload)->assertStatus(201);
    }

    $throttled = rptFile($ravi, $payload)->assertStatus(429);

    $throttled->assertJsonPath('error.code', 'rate_limited')->assertHeader('Retry-After');

    expect($throttled->json('error.retry_after'))->toBeGreaterThan(0)
        ->and(rptRows())->toHaveCount(10);
});

it('prints the reports newest first, one line each, and no message body anywhere', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $body = rptSentinel();
    $messageId = (int) send($asha, $cid, $body)->assertStatus(201)->json('d.message_id');

    $first = (int) rptFile($ravi, [
        'reported_user_id' => $ashaId, 'conversation_id' => $cid, 'reason' => 'spam',
        'note' => "two lines\nin one note",
    ])->assertStatus(201)->json('report_id');

    $second = (int) rptFile($ravi, [
        'reported_user_id' => $ashaId, 'conversation_id' => $cid, 'message_id' => $messageId,
        'reason' => 'harassment',
    ])->assertStatus(201)->json('report_id');

    $output = rptCommand();
    $lines = array_values(array_filter(explode("\n", trim($output)), fn (string $l): bool => $l !== ''));

    // A header and exactly two records: the note's own newline was flattened, so one report is
    // one line whatever the reporter typed.
    expect($lines)->toHaveCount(3)
        ->and($lines[0])->toStartWith("id\tcreated_at\t");

    /*
     * NEWEST FIRST, and this is the assertion the `id DESC` tiebreaker exists for: both
     * reports were filed inside one transaction, so Postgres gave them the same `created_at`
     * to the millisecond and `ORDER BY created_at` alone would return them in whatever order
     * the plan produced.
     */
    expect($lines[1])->toStartWith("{$second}\t")
        ->and($lines[2])->toStartWith("{$first}\t");

    $columns = explode("\t", $lines[2]);

    expect($columns)->toHaveCount(10)
        ->and($columns[6])->toBe('spam')
        ->and($columns[7])->toBe((string) $cid)
        // No message named: a dash, never an empty column that would shift every field after
        // it for anything reading this with `cut`.
        ->and($columns[8])->toBe('-')
        ->and($columns[9])->toBe('two lines in one note');

    expect(explode("\t", $lines[1])[8])->toBe((string) $messageId);

    // The command joins `users` and never `messages`, so the body it could print does not
    // exist in its query.
    expect($output)->not->toContain($body)
        ->and($output)->toContain('@ravi_k')
        ->and($output)->toContain('@asha');
});

it('narrows the listing by the reported user and by --since, and says so when nothing matches', function () {
    ['ravi' => $ravi, 'asha_id' => $ashaId, 'cid' => $cid] = pair();
    ['token' => $bo, 'user' => $boUser] = signIn('bo@example.com', 'bo_carter');

    $withBo = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $boUser->id])
        ->assertOk()->json('conversation.id');

    rptFile($ravi, ['reported_user_id' => $ashaId, 'conversation_id' => $cid, 'reason' => 'spam'])
        ->assertStatus(201);
    rptFile($ravi, ['reported_user_id' => (int) $boUser->id, 'conversation_id' => $withBo, 'reason' => 'other'])
        ->assertStatus(201);

    // By handle, with and without the @, and by raw id -- all one filter, and it is the
    // REPORTED side, which is what `reports_reported_idx` serves.
    foreach (['asha', '@asha', (string) $ashaId] as $needle) {
        $output = rptCommand(['--user' => $needle]);

        expect($output)->toContain('@asha')
            ->and($output)->not->toContain('@bo_carter');
    }

    expect(rptCommand(['--since' => '-1 hour']))->toContain('@asha');
    expect(rptCommand(['--since' => '+1 hour']))->toContain('no reports');

    // A handle that resolves to nobody FAILS rather than listing nothing: "no reports" for a
    // typo reads as "this account is clean".
    test()->artisan('skein:reports', ['--user' => 'nobody_at_all'])->assertFailed();
    test()->artisan('skein:reports', ['--since' => 'the day before yesterdayish'])->assertFailed();
});

/**
 * `skein:reports`, run for its stdout. `Artisan::call` rather than `$this->artisan(...)`
 * because what is asserted here is the RENDERED TEXT -- the column layout and the ordering --
 * and the pending-command assertions cannot see it.
 *
 * @param  array<string, mixed>  $options
 */
function rptCommand(array $options = []): string
{
    Artisan::call('skein:reports', $options);

    return Artisan::output();
}
