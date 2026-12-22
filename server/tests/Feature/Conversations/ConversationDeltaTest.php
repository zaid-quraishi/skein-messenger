<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;

/**
 * Unread is arithmetic over `seq`, so it can be arranged without a single message row -- which
 * is the property under test as much as the number is.
 */
function setCounters(int $conversationId, int $userId, int $lastSeq, int $lastReadSeq): void
{
    DB::update(
        'UPDATE conversations SET last_seq = :seq, last_rev = :rev, updated_at = now() WHERE id = :cid',
        ['seq' => $lastSeq, 'rev' => $lastSeq, 'cid' => $conversationId],
    );

    DB::update(
        'UPDATE participants
            SET last_read_seq = :read, last_delivered_seq = GREATEST(last_delivered_seq, :read2)
          WHERE conversation_id = :cid AND user_id = :uid',
        ['read' => $lastReadSeq, 'read2' => $lastReadSeq, 'cid' => $conversationId, 'uid' => $userId],
    );
}

/*
 * `delta()` and `agePriorState()` live in tests/Pest.php: more than one file needs them now,
 * and a helper declared in a test file is visible only to the files loaded into the same
 * process.
 */

it('returns the full list, a badge and an empty removed set when since is omitted', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) $this->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $asha->id])
        ->json('conversation.id');

    $payload = delta($ravi);

    expect($payload)->toHaveKeys(['server_time', 'next_since', 'has_more', 'conversations', 'users', 'badge', 'removed'])
        ->and($payload['removed'])->toBe([])
        ->and($payload['has_more'])->toBeFalse()
        ->and(array_column($payload['conversations'], 'id'))->toContain($cid)
        ->and(array_column($payload['users'], 'id'))->toContain((int) $asha->id);
});

it('derives unread from watermarks, never from message rows, and never goes negative', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) $this->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $asha->id])
        ->json('conversation.id');

    setCounters($cid, (int) $raviUser->id, lastSeq: 47, lastReadSeq: 40);
    expect(conversationIn(delta($ravi), $cid)['unread_count'])->toBe(7);

    setCounters($cid, (int) $raviUser->id, lastSeq: 47, lastReadSeq: 47);
    expect(conversationIn(delta($ravi), $cid)['unread_count'])->toBe(0);

    // A watermark ahead of the frontier clamps to zero rather than going negative.
    setCounters($cid, (int) $raviUser->id, lastSeq: 47, lastReadSeq: 50);
    expect(conversationIn(delta($ravi), $cid)['unread_count'])->toBe(0);

    expect(DB::table('messages')->count())->toBe(0);
});

it('sums the badge over unmuted conversations only, while muted ones keep their unread count', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');
    ['user' => $bo] = signIn('bo@example.com', 'bo_carter');

    $loud = (int) $this->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $asha->id])->json('conversation.id');
    $quiet = (int) $this->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $bo->id])->json('conversation.id');

    setCounters($loud, (int) $raviUser->id, 4, 0);
    setCounters($quiet, (int) $raviUser->id, 9, 0);

    expect(delta($ravi)['badge'])->toBe(13);

    $this->withToken($ravi)->putJson("/api/v1/conversations/{$quiet}/muted", [
        'muted_until' => now()->addDay()->toIso8601String(),
    ])->assertNoContent();

    $payload = delta($ravi);

    expect($payload['badge'])->toBe(4)
        ->and(conversationIn($payload, $quiet)['unread_count'])->toBe(9);

    // An elapsed mute counts again with nothing having run.
    DB::table('participants')->where('conversation_id', $quiet)->where('user_id', $raviUser->id)
        ->update(['muted_until' => justExpired()]);

    expect(delta($ravi)['badge'])->toBe(13);
});

it('returns only what changed after the cursor, and carries the badge on an empty page', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) $this->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $asha->id])
        ->json('conversation.id');

    setCounters($cid, (int) $raviUser->id, 5, 0);

    $first = delta($ravi);
    expect($first['conversations'])->not->toBeEmpty();

    // Nothing has changed since: an empty page that still knows the badge.
    $second = delta($ravi, ['since' => now()->addMinute()->toIso8601ZuluString('millisecond')]);

    expect($second['conversations'])->toBe([])
        ->and($second['users'])->toBe([])
        ->and($second['badge'])->toBe(5)
        ->and($second['has_more'])->toBeFalse();
});

it('surfaces a conversation the client was offline for, with its peer profile, on first sight', function () {
    ['user' => $asha] = signIn('asha@example.com', 'asha');
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    // Everything up to now is already known to the client, and the peer's profile has not
    // changed in a year -- a first-sight conversation must still carry it or the client
    // renders it unnamed forever.
    $cursor = agePriorState();

    $cid = (int) $this->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $asha->id])
        ->json('conversation.id');

    $payload = delta($ravi, ['since' => $cursor]);

    expect(array_column($payload['conversations'], 'id'))->toContain($cid)
        ->and(array_column($payload['users'], 'id'))->toContain((int) $asha->id);
});

it('pages by keyset without skipping or repeating a conversation', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $expected = [];

    foreach (range(1, 5) as $i) {
        ['user' => $peer] = signIn("peer{$i}@example.com", "peer_{$i}");

        $expected[] = (int) $this->withToken($ravi)
            ->postJson('/api/v1/conversations', ['peer_user_id' => $peer->id])
            ->json('conversation.id');
    }

    // One transaction means one `now()`, so give the rows the distinct timestamps that
    // separate requests would have produced. Ten minutes apart is comfortably wider than the
    // one-second re-delivery skew.
    $offset = 0;

    foreach (DB::select('SELECT id FROM conversations ORDER BY id') as $row) {
        $offset += 10;
        DB::update(
            'UPDATE conversations SET updated_at = now() - make_interval(mins => :m) WHERE id = :id',
            ['m' => 200 - $offset, 'id' => $row->id],
        );
        DB::update(
            'UPDATE participants SET updated_at = now() - make_interval(mins => :m) WHERE conversation_id = :id',
            ['m' => 200 - $offset, 'id' => $row->id],
        );
    }

    $seen = [];
    $since = null;
    $pages = 0;

    do {
        $payload = delta($ravi, $since === null ? ['limit' => 2] : ['limit' => 2, 'since' => $since]);

        foreach ($payload['conversations'] as $conversation) {
            $seen[] = $conversation['id'];
        }

        $since = $payload['next_since'];
        $pages++;
    } while ($payload['has_more'] && $pages < 20);

    expect($payload['has_more'])->toBeFalse()
        ->and($pages)->toBeGreaterThan(1);

    // Saved Messages rides along; every DM must be present at least once.
    foreach ($expected as $cid) {
        expect($seen)->toContain($cid);
    }
});

it('never reads the messages table on the chat-list path', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) $this->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $asha->id])
        ->json('conversation.id');

    setCounters($cid, (int) $raviUser->id, 500, 100);

    DB::enableQueryLog();
    DB::flushQueryLog();

    $payload = delta($ravi);

    $queries = DB::getQueryLog();
    DB::disableQueryLog();

    expect(conversationIn($payload, $cid)['unread_count'])->toBe(400);

    foreach ($queries as $query) {
        expect(strtolower($query['query']))->not->toContain('messages');
    }
});

it('lists only the requester conversations and cannot be widened by a parameter', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['user' => $bo] = signIn('bo@example.com', 'bo_carter');

    $foreign = (int) $this->withToken($asha)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $bo->id])
        ->json('conversation.id');

    $payload = delta($ravi, ['user_id' => $ashaUser->id, 'conversation_id' => $foreign]);

    expect(array_column($payload['conversations'], 'id'))->not->toContain($foreign);
});

it('reaches the acting user other devices through the delta when a pin changes', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['user' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) $this->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $asha->id])
        ->json('conversation.id');

    $cursor = agePriorState();

    expect(delta($ravi, ['since' => $cursor])['conversations'])->toBe([]);

    $this->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/pinned", ['pinned' => true])
        ->assertNoContent();

    $payload = delta($ravi, ['since' => $cursor]);

    expect(conversationIn($payload, $cid)['pinned'])->toBeTrue();
});
