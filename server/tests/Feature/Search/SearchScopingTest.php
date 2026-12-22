<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

/*
 * Scoping
 *
 * The participants join is the authorisation.
 */

/** A term no other row in the database could carry. */
function searchNonce(): string
{
    return 'zqx'.Str::lower(Str::random(12));
}

it('never returns a message from a conversation the caller is not in', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId] = pair();
    ['token' => $priya, 'user' => $priyaUser] = signIn('priya@example.com', 'priya');

    // A conversation Ravi has nothing to do with.
    $theirs = (int) test()->withToken($asha)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $priyaUser->id])
        ->json('conversation.id');

    $term = searchNonce();

    send($asha, $theirs, "a private thing about {$term}")->assertCreated();

    // By term.
    expect(searchIds($ravi, $term))->toBe([]);
    // By from_user_id -- naming the sender does not widen the scope.
    expect(searchIds($ravi, $term, ['from_user_id' => $ashaId]))->toBe([]);
    // By conversation_id -- naming the conversation does not widen it either.
    expect(searchIds($ravi, $term, ['conversation_id' => $theirs]))->toBe([]);

    // ...and the participants do find it, so the assertions above are about scoping rather
    // than about a query that matches nothing.
    expect(searchIds($asha, $term))->toHaveCount(1);
    expect(searchIds($priya, $term))->toHaveCount(1);
});

it('stops returning a conversation the caller has left', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    signIn('asha@example.com', 'asha');
    signIn('priya@example.com', 'priya');

    $cid = (int) createGroup($ravi, ['asha', 'priya'])->assertCreated()->json('conversation.id');

    $term = searchNonce();

    send($ravi, $cid, "sunday plans {$term}")->assertCreated();

    expect(searchIds($ravi, $term))->toHaveCount(1);

    test()->withToken($ravi)
        ->deleteJson("/api/v1/conversations/{$cid}/participants/me")
        ->assertNoContent();

    /*
     * `left_at IS NULL` in the join, not "is there a participants row" -- the row is still
     * there after a leave (it holds the watermarks and the history of the membership), so a
     * naive existence check goes on returning every message of a group the user walked out of.
     */
    expect(DB::table('participants')
        ->where('conversation_id', $cid)
        ->whereNotNull('left_at')
        ->count())->toBe(1);

    expect(searchIds($ravi, $term))->toBe([]);
    expect(searchIds($ravi, $term, ['conversation_id' => $cid]))->toBe([]);
});

it('lets a member added later search the history that predates them', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    signIn('asha@example.com', 'asha');
    ['token' => $priya] = signIn('priya@example.com', 'priya');

    $cid = (int) createGroup($ravi, ['asha'])->assertCreated()->json('conversation.id');

    $term = searchNonce();

    send($ravi, $cid, "before priya arrived {$term}")->assertCreated();

    expect(searchIds($priya, $term))->toBe([]);

    test()->withToken($ravi)
        ->postJson("/api/v1/conversations/{$cid}/participants", ['username' => 'priya'])
        ->assertOk();

    /*
     * A new member sees the whole history -- the join has no `joined_at` comparison, and
     * adding one would be a second, contradictory history rule beside `/sync`, which serves a
     * group from `seq = 1` on first sight.
     */
    expect(searchIds($priya, $term))->toHaveCount(1);
});

it('answers byte-identically for an out-of-scope conversation and one that matches nothing', function () {
    ['ravi' => $ravi, 'asha' => $asha] = pair();
    ['user' => $priyaUser] = signIn('priya@example.com', 'priya');

    $theirs = (int) test()->withToken($asha)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $priyaUser->id])
        ->json('conversation.id');

    $term = searchNonce();

    send($asha, $theirs, "something about {$term}")->assertCreated();

    $outOfScope = searchApi($ravi, $term, ['conversation_id' => $theirs]);
    $nonexistent = searchApi($ravi, $term, ['conversation_id' => 9_999_999]);

    /*
     * The non-disclosure rule asserted as an EQUALITY rather than argued. A 404 for "a
     * conversation you are not in" would make this endpoint a membership oracle over every
     * conversation id on the server, reachable by any authenticated caller and far cheaper to
     * walk than `/users?username=`.
     *
     * Byte-identical bodies mean there is nothing to distinguish -- not a status, not a key,
     * not a `has_more`, not a `next_cursor`.
     */
    $outOfScope->assertOk();
    $nonexistent->assertOk();

    expect($outOfScope->getContent())->toBe($nonexistent->getContent());
    expect($outOfScope->json())->toBe([
        'results' => [],
        'next_cursor' => null,
        'has_more' => false,
    ]);
});

it('returns an empty set rather than a 404 for an unknown sender', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $term = searchNonce();

    send($ravi, $cid, "hello {$term}")->assertCreated();

    $unknown = searchApi($ravi, $term, ['from_user_id' => 9_999_999]);
    $unknown->assertOk();

    expect($unknown->json('results'))->toBe([]);

    // A user-existence oracle would be the same defect wearing the other hat.
    ['user' => $priyaUser] = signIn('priya@example.com', 'priya');

    $stranger = searchApi($ravi, $term, ['from_user_id' => (int) $priyaUser->id]);
    $stranger->assertOk();

    expect($stranger->getContent())->toBe($unknown->getContent());
});

it('gives two users different sets for one identical query', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();
    ['token' => $priya, 'user' => $priyaUser] = signIn('priya@example.com', 'priya');

    $theirs = (int) test()->withToken($asha)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $priyaUser->id])
        ->json('conversation.id');

    $term = searchNonce();

    $shared = (int) send($ravi, $cid, "shared {$term}")->assertCreated()->json('d.message_id');
    $other = (int) send($asha, $theirs, "other {$term}")->assertCreated()->json('d.message_id');

    expect(searchIds($ravi, $term))->toBe([$shared]);
    expect(searchIds($priya, $term))->toBe([$other]);
    // Asha is in both, so hers is the union -- newest first.
    expect(searchIds($asha, $term))->toBe([$other, $shared]);
});
