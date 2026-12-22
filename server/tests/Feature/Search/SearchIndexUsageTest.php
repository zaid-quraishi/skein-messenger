<?php

declare(strict_types=1);

use App\Actions\Search\SearchMessages;
use App\Support\SearchTerms;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

/*
 * The index is used
 *
 * This is the one test that catches somebody "tidying" `to_tsvector('simple', m.body)` in
 * `SearchMessages` into `to_tsvector(m.body)` and silently converting every search in the
 * product into a sequential scan of `messages`.
 */

/**
 * Enough rows, with enough distinct terms, that the planner has a real choice to make -- plus
 * an `ANALYZE`, without which it is guessing from defaults.
 */
function searchSeedCorpus(int $conversationId, int $senderId, string $needle, int $n = 3000): void
{
    $base = (int) DB::table('conversations')->where('id', $conversationId)->value('last_seq');
    $rows = [];

    for ($i = 1; $i <= $n; $i++) {
        // One row in `$n` carries the needle; the rest are noise with their own vocabulary, so
        // the term is genuinely selective.
        $body = $i === 1
            ? "the {$needle} is here"
            : 'filler'.$i.' lorem'.($i % 97).' ipsum'.($i % 31);

        $rows[] = [
            'conversation_id' => $conversationId,
            'sender_id' => $senderId,
            'sender_device_id' => null,
            'client_id' => (string) Str::uuid(),
            'parent_message_id' => null,
            'seq' => $base + $i,
            'rev' => $base + $i,
            'type' => 'text',
            'body' => $body,
            'created_at' => now(),
            'edited_at' => null,
            'deleted_at' => null,
        ];
    }

    foreach (array_chunk($rows, 1000) as $chunk) {
        DB::table('messages')->insert($chunk);
    }

    DB::table('conversations')->where('id', $conversationId)->update([
        'last_seq' => $base + $n,
        'last_rev' => $base + $n,
    ]);

    DB::statement('ANALYZE messages');
}

/** @param  array<string, mixed>  $bindings */
function searchExplain(string $sql, array $bindings): string
{
    return implode("\n", array_map(
        static fn (object $row): string => (string) $row->{'QUERY PLAN'},
        DB::select('EXPLAIN '.$sql, $bindings),
    ));
}

it('serves the endpoint query from a bitmap index scan on messages_body_search_idx', function () {
    ['ravi_id' => $raviId, 'cid' => $cid] = pair();

    $needle = 'zqindex'.Str::lower(Str::random(10));

    searchSeedCorpus($cid, $raviId, $needle);

    [$sql, $bindings] = app(SearchMessages::class)->query(
        userId: $raviId,
        tsQuery: SearchTerms::toTsQuery(SearchTerms::tokens($needle)),
        limit: 30,
    );

    $plan = searchExplain($sql, $bindings);

    expect($plan)->toContain('messages_body_search_idx');
    expect($plan)->toContain('Bitmap Index Scan');
    expect($plan)->not->toContain('Seq Scan on messages');
});

it('would not use the index if the expression were written without its configuration', function () {
    ['ravi_id' => $raviId, 'cid' => $cid] = pair();

    $needle = 'zqindex'.Str::lower(Str::random(10));

    searchSeedCorpus($cid, $raviId, $needle);

    $tsq = SearchTerms::toTsQuery(SearchTerms::tokens($needle));

    /*
     * The mirror image, written down so the assertion above is not mistaken for a tautology.
     * `to_tsvector(m.body)` resolves against `default_text_search_config` -- a DIFFERENT
     * expression from the one the index was built on -- so the planner cannot use the index
     * for it at all, even though the query looks right and returns plausible rows.
     *
     * This is exactly the edit the test above exists to catch.
     */
    $wrong = <<<'SQL'
        SELECT m.id
          FROM messages m
         WHERE to_tsvector(m.body) @@ to_tsquery('simple', :tsq)
    SQL;

    $plan = searchExplain($wrong, ['tsq' => $tsq]);

    expect($plan)->not->toContain('messages_body_search_idx');
    expect($plan)->toContain('Seq Scan on messages');
});

it('keeps has_link as a recheck over rows the index already produced', function () {
    ['ravi_id' => $raviId, 'cid' => $cid] = pair();

    $needle = 'zqindex'.Str::lower(Str::random(10));

    searchSeedCorpus($cid, $raviId, $needle);

    [$sql, $bindings] = app(SearchMessages::class)->query(
        userId: $raviId,
        tsQuery: SearchTerms::toTsQuery(SearchTerms::tokens($needle)),
        hasLink: true,
        limit: 30,
    );

    $plan = searchExplain($sql, $bindings);

    /*
     * `body ~* 'https?://'` has no index and can have none, so the only thing bounding it is
     * that it can never be the access path -- it runs as a filter on rows the GIN bitmap
     * already produced. That is also why at least one term is mandatory: remove the term and
     * this regex becomes a full scan of the caller's entire corpus.
     */
    expect($plan)->toContain('messages_body_search_idx');
    expect($plan)->toContain('Bitmap Index Scan');
    expect($plan)->not->toContain('Seq Scan on messages');
});

it('has a valid index to use in the first place', function () {
    // A CREATE INDEX CONCURRENTLY that fails leaves an INVALID index behind: it still costs
    // write overhead on every insert and is never used for reads.
    $row = DB::selectOne(<<<'SQL'
        SELECT x.indisvalid, pg_get_indexdef(x.indexrelid) AS definition
          FROM pg_index x
          JOIN pg_class i ON i.oid = x.indexrelid
         WHERE i.relname = 'messages_body_search_idx'
    SQL);

    expect($row)->not->toBeNull();
    expect($row->indisvalid)->toBeTrue();
    expect($row->definition)->toContain('USING gin');
    expect($row->definition)->toContain("to_tsvector('simple'::regconfig, body)");
    // Not partial: `messages_deleted_has_no_body` already keeps tombstones out for free, so a
    // `WHERE deleted_at IS NULL` would buy zero bytes in exchange for a predicate every future
    // query must carry to stay index-eligible.
    expect($row->definition)->not->toContain('WHERE');
});
