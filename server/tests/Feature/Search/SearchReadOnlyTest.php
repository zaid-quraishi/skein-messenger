<?php

declare(strict_types=1);

use App\Jobs\FanOutMessage;
use App\Jobs\FanOutReaction;
use App\Jobs\SendPushNotification;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;
use Illuminate\Support\Str;

/*
 * Search adds no write
 *
 * Asserted in the shape the interactions change asserted its own negatives: the absence is
 * mechanical, not argued.
 */

/**
 * Every row count in the schema, in one value. "Writes no row of any kind" is then a
 * comparison rather than a list of tables somebody has to keep current as the schema grows.
 *
 * @return array<string, int>
 */
function searchRowCounts(): array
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

it('dispatches no job, allocates no counter and writes no row', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $term = 'zqro'.Str::lower(Str::random(12));

    send($ravi, $cid, "something {$term} https://example.com")->assertCreated();

    Queue::fake();

    $before = searchRowCounts();
    $conversationBefore = (array) DB::table('conversations')->find($cid);

    searchApi($ravi, $term)->assertOk();
    searchApi($ravi, $term, ['has_link' => 1, 'limit' => 5])->assertOk();
    searchApi($ravi, 'nothing-matches-this-'.$term)->assertOk();

    Queue::assertNotPushed(FanOutMessage::class);
    Queue::assertNotPushed(FanOutReaction::class);
    Queue::assertNotPushed(SendPushNotification::class);
    Queue::assertNothingPushed();

    // No row of any kind, in any table -- including `messages`, `jobs`, `problem_reports` and
    // anything a future migration adds.
    expect(searchRowCounts())->toBe($before);

    /*
     * And the conversation row is byte-identical: no `seq` allocated, no `rev` allocated, and
     * none of the four denormalised chat-list columns touched. `updated_at` is included in the
     * comparison deliberately -- a write that changed nothing visible would still move it.
     */
    expect((array) DB::table('conversations')->find($cid))->toBe($conversationBefore);
});

it('leaves every participant watermark exactly where it found it', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $term = 'zqro'.Str::lower(Str::random(12));

    send($ravi, $cid, "watermark {$term}")->assertCreated();

    $before = DB::table('participants')->where('conversation_id', $cid)->orderBy('user_id')->get()
        ->map(fn ($row): array => (array) $row)->all();

    searchApi($ravi, $term)->assertOk();

    expect(DB::table('participants')->where('conversation_id', $cid)->orderBy('user_id')->get()
        ->map(fn ($row): array => (array) $row)->all())->toBe($before);
});

it('computes the identical query twice rather than replaying a stored result', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $term = 'zqro'.Str::lower(Str::random(12));

    send($ravi, $cid, "cached? {$term}")->assertCreated();

    DB::flushQueryLog();
    DB::enableQueryLog();

    $first = searchApi($ravi, $term)->assertOk()->json();
    $second = searchApi($ravi, $term)->assertOk()->json();

    $searches = array_values(array_filter(
        DB::getQueryLog(),
        static fn (array $entry): bool => str_contains($entry['query'], "to_tsvector('simple', m.body)"),
    ));

    DB::disableQueryLog();

    expect($searches)->toHaveCount(2);
    expect($second)->toBe($first);
});

it('stores nothing about the query anywhere in the schema', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $sentinel = 'zqro'.Str::lower(Str::random(20));

    send($ravi, $cid, 'an ordinary body')->assertCreated();

    searchApi($ravi, $sentinel)->assertOk();

    /*
     * No search-history table, no search-history column, no analytics row. The assertion is
     * made over EVERY text-ish column of every table rather than a list somebody has to keep
     * current -- if a future change adds a `search_log`, this fails.
     */
    $columns = DB::select(<<<'SQL'
        SELECT table_name AS "table", column_name AS "column"
          FROM information_schema.columns
         WHERE table_schema = 'public'
           AND data_type IN ('text', 'character varying', 'jsonb', 'json', 'citext')
    SQL);

    foreach ($columns as $column) {
        $hits = (int) DB::selectOne(sprintf(
            'SELECT count(*) AS n FROM %s WHERE CAST(%s AS text) LIKE :needle',
            '"'.$column->table.'"',
            '"'.$column->column.'"',
        ), ['needle' => '%'.$sentinel.'%'])->n;

        expect($hits)->toBe(0, "{$column->table}.{$column->column} retained the query text");
    }
});
