<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

/*
 * Every operator constrains
 *
 * The property asserted for each filter is the same one, and it is stronger than "the filter
 * returns something plausible":
 *
 * filtered ⊂ unfiltered, and unfiltered \ filtered == exactly the rows that fail that
 * predicate.
 */

/** A term no other row in the database could carry. */
function searchOpNonce(): string
{
    return 'zqw'.Str::lower(Str::random(12));
}

/**
 * `created_at` is the TRANSACTION timestamp under `RefreshDatabase`, so every row a test
 * writes shares one. Ageing a specific message restores the distinction real elapsed time
 * would provide -- the same trick `agePriorState` plays for the conversation delta's cursor.
 */
function ageMessage(int $messageId, string $by): void
{
    DB::update("UPDATE messages SET created_at = now() - interval '{$by}' WHERE id = ?", [$messageId]);
}

it('narrows by from_user_id to exactly the rows that other sender wrote', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $term = searchOpNonce();

    $mine = (int) send($ravi, $cid, "mine {$term}")->assertCreated()->json('d.message_id');
    $theirs = (int) send($asha, $cid, "theirs {$term}")->assertCreated()->json('d.message_id');

    $all = searchIds($ravi, $term);

    expect($all)->toBe([$theirs, $mine]);
    expect(searchIds($ravi, $term, ['from_user_id' => $raviId]))->toBe([$mine]);
    expect(searchIds($ravi, $term, ['from_user_id' => $ashaId]))->toBe([$theirs]);

    // The two halves partition the whole, with nothing invented and nothing lost.
    expect(array_merge(
        searchIds($ravi, $term, ['from_user_id' => $ashaId]),
        searchIds($ravi, $term, ['from_user_id' => $raviId]),
    ))->toBe($all);
});

it('narrows by conversation_id to exactly that conversation', function () {
    ['ravi' => $ravi, 'cid' => $dm] = pair();
    signIn('priya@example.com', 'priya');

    $group = (int) createGroup($ravi, ['priya'])->assertCreated()->json('conversation.id');

    $term = searchOpNonce();

    $inDm = (int) send($ravi, $dm, "dm {$term}")->assertCreated()->json('d.message_id');
    $inGroup = (int) send($ravi, $group, "group {$term}")->assertCreated()->json('d.message_id');

    $all = searchIds($ravi, $term);

    expect($all)->toBe([$inGroup, $inDm]);
    expect(searchIds($ravi, $term, ['conversation_id' => $dm]))->toBe([$inDm]);
    expect(searchIds($ravi, $term, ['conversation_id' => $group]))->toBe([$inGroup]);
});

it('narrows by before and after to exactly the rows inside the bound', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $term = searchOpNonce();

    $old = (int) send($ravi, $cid, "old {$term}")->assertCreated()->json('d.message_id');
    $mid = (int) send($ravi, $cid, "mid {$term}")->assertCreated()->json('d.message_id');
    $new = (int) send($ravi, $cid, "new {$term}")->assertCreated()->json('d.message_id');

    ageMessage($old, '10 days');
    ageMessage($mid, '5 days');

    $cutoffOlder = (string) DB::selectOne("SELECT (now() - interval '7 days') AS t")->t;
    $cutoffNewer = (string) DB::selectOne("SELECT (now() - interval '2 days') AS t")->t;

    $all = searchIds($ravi, $term);

    expect($all)->toBe([$new, $mid, $old]);

    // `before` is strictly less than the instant; `after` is at or after it.
    expect(searchIds($ravi, $term, ['before' => $cutoffOlder]))->toBe([$old]);
    expect(searchIds($ravi, $term, ['after' => $cutoffOlder]))->toBe([$new, $mid]);
    expect(searchIds($ravi, $term, ['after' => $cutoffNewer]))->toBe([$new]);

    // The open interval between two bounds.
    expect(searchIds($ravi, $term, ['after' => $cutoffOlder, 'before' => $cutoffNewer]))->toBe([$mid]);

    // A bound either side of everything is the unfiltered set and the empty set.
    $ancient = (string) DB::selectOne("SELECT (now() - interval '30 days') AS t")->t;

    expect(searchIds($ravi, $term, ['after' => $ancient]))->toBe($all);
    expect(searchIds($ravi, $term, ['before' => $ancient]))->toBe([]);
});

it('narrows by has_link to exactly the bodies carrying a scheme-bearing URL', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $term = searchOpNonce();

    $https = (int) send($ravi, $cid, "look {$term} https://example.com/x")->assertCreated()->json('d.message_id');
    $http = (int) send($ravi, $cid, "look {$term} http://example.com/x")->assertCreated()->json('d.message_id');
    $upper = (int) send($ravi, $cid, "look {$term} HTTPS://EXAMPLE.COM")->assertCreated()->json('d.message_id');
    $bare = (int) send($ravi, $cid, "look {$term} example.com")->assertCreated()->json('d.message_id');
    $none = (int) send($ravi, $cid, "look {$term} nothing here")->assertCreated()->json('d.message_id');

    $all = searchIds($ravi, $term);

    expect($all)->toBe([$none, $bare, $upper, $http, $https]);

    /*
     * A bare domain with no scheme is not a link for this purpose, on either executor -- the
     * client's half is two `LIKE`s (`'%http://%' OR '%https://%'`), which is exactly the set
     * this regex matches, and SQLite's ASCII-case-insensitive `LIKE` matches `~*`.
     */
    $withLink = searchIds($ravi, $term, ['has_link' => 1]);

    expect($withLink)->toBe([$upper, $http, $https]);
    expect(array_diff($all, $withLink))->toBe([0 => $none, 1 => $bare]);

    // has_link=0 is the unfiltered set, not the complement: the parameter adds a constraint or
    // it does not, and it never subtracts one.
    expect(searchIds($ravi, $term, ['has_link' => 0]))->toBe($all);
});

it('never lets a tombstone satisfy has_link', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $term = searchOpNonce();

    $id = (int) send($ravi, $cid, "{$term} https://example.com")->assertCreated()->json('d.message_id');

    expect(searchIds($ravi, $term, ['has_link' => 1]))->toBe([$id]);

    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    // The destroyed body was not examined: there is nothing left to examine.
    expect(searchIds($ravi, $term, ['has_link' => 1]))->toBe([]);
    expect(DB::table('messages')->where('id', $id)->value('body'))->toBeNull();
});

it('combines from_user_id with has_link and terms conjunctively', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    $term = searchOpNonce();

    $wanted = (int) send($asha, $cid, "{$term} recipe https://example.com/r")->assertCreated()->json('d.message_id');
    send($asha, $cid, "{$term} recipe with no link")->assertCreated();
    send($asha, $cid, "{$term} https://example.com/other")->assertCreated();
    send($ravi, $cid, "{$term} recipe https://example.com/mine")->assertCreated();

    expect(searchIds($ravi, "{$term} recipe", ['from_user_id' => $ashaId, 'has_link' => 1]))
        ->toBe([$wanted]);
});

it('combines conversation_id with a date range', function () {
    ['ravi' => $ravi, 'cid' => $dm] = pair();
    signIn('priya@example.com', 'priya');

    $group = (int) createGroup($ravi, ['priya'])->assertCreated()->json('conversation.id');

    $term = searchOpNonce();

    $wanted = (int) send($ravi, $dm, "dm mid {$term}")->assertCreated()->json('d.message_id');
    $dmOld = (int) send($ravi, $dm, "dm old {$term}")->assertCreated()->json('d.message_id');
    $groupMid = (int) send($ravi, $group, "group mid {$term}")->assertCreated()->json('d.message_id');

    ageMessage($wanted, '5 days');
    ageMessage($dmOld, '10 days');
    ageMessage($groupMid, '5 days');

    $after = (string) DB::selectOne("SELECT (now() - interval '7 days') AS t")->t;
    $before = (string) DB::selectOne("SELECT (now() - interval '2 days') AS t")->t;

    expect(searchIds($ravi, $term, ['conversation_id' => $dm, 'after' => $after, 'before' => $before]))
        ->toBe([$wanted]);
});

it('AND-s bare terms so each one only narrows', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $term = searchOpNonce();

    $both = (int) send($ravi, $cid, "{$term} cheese board")->assertCreated()->json('d.message_id');
    $one = (int) send($ravi, $cid, "{$term} cheese only")->assertCreated()->json('d.message_id');

    expect(searchIds($ravi, $term))->toBe([$one, $both]);
    expect(searchIds($ravi, "{$term} cheese"))->toBe([$one, $both]);
    expect(searchIds($ravi, "{$term} cheese board"))->toBe([$both]);
    // Order is irrelevant: AND is commutative and so is the query.
    expect(searchIds($ravi, "board cheese {$term}"))->toBe([$both]);
});

it('matches a word prefix and does not stem', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $term = searchOpNonce();

    $running = (int) send($ravi, $cid, "{$term} running late")->assertCreated()->json('d.message_id');

    // Prefix matching is what supplies as-you-type behaviour, in every language.
    expect(searchIds($ravi, "{$term} runn"))->toBe([$running]);

    /*
     * `simple`, never `english`. A stemming configuration is a LANGUAGE decision baked into an
     * index and this corpus has no language: `english` would stem "running" -> "run" and make
     * this query match, which is right for one user and wrong for every Turkish, Hindi or
     * Japanese conversation.
     */
    expect(searchIds($ravi, "{$term} ran"))->toBe([]);
});
