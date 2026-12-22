<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;

function astArchive(string $token, int $cid, bool $archived): void
{
    test()->withToken($token)->putJson("/api/v1/conversations/{$cid}/archived", ['archived' => $archived])
        ->assertNoContent();
}

function astMarker(int $cid, int $userId): ?string
{
    return DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $userId])->value('archived_at');
}

it('keeps a conversation archived when a message arrives, and out of the badge', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $me, 'cid' => $cid] = pair();

    send($asha, $cid, 'one')->assertCreated();
    send($asha, $cid, 'two')->assertCreated();

    expect(delta($ravi)['badge'])->toBe(2);

    astArchive($ravi, $cid, true);

    // `now()` is the frozen transaction timestamp under RefreshDatabase, so the marker is
    // moved back to make the next message strictly LATER than it -- the case the old
    // arithmetic un-archived.
    DB::update(
        "UPDATE participants SET archived_at = archived_at - interval '1 minute' WHERE conversation_id = ? AND user_id = ?",
        [$cid, $me],
    );
    $marker = astMarker($cid, $me);

    send($asha, $cid, 'three, into an archived chat')->assertCreated();

    expect((bool) DB::scalar(<<<'SQL'
        SELECT c.last_message_at > p.archived_at
          FROM conversations c JOIN participants p ON p.conversation_id = c.id
         WHERE c.id = ? AND p.user_id = ?
    SQL, [$cid, $me]))->toBeTrue();

    $payload = delta($ravi);
    $row = conversationIn($payload, $cid);

    // Still archived: the column is untouched and the delta serves it.
    expect(astMarker($cid, $me))->toBe($marker)
        ->and($row['archived_at'])->not->toBeNull()
        // Its own count is still there, shown inside the archived destination...
        ->and($row['unread_count'])->toBe(3)
        // ...and none of it is on the badge.
        ->and($payload['badge'])->toBe(0);

    // Unarchiving is the one way back, and the badge takes the count again.
    astArchive($ravi, $cid, false);

    $payload = delta($ravi);

    expect(astMarker($cid, $me))->toBeNull()
        ->and(conversationIn($payload, $cid)['archived_at'])->toBeNull()
        ->and($payload['badge'])->toBe(3);
});

it('stamps the request instant, not the newest message', function () {
    ['ravi' => $ravi, 'ravi_id' => $me, 'cid' => $cid] = pair();

    // A newest message stamped after the request: the old GREATEST would copy it; the marker
    // is the moment of archiving and nothing else.
    DB::update("UPDATE conversations SET last_message_at = now() + interval '1 hour' WHERE id = ?", [$cid]);

    astArchive($ravi, $cid, true);

    expect((bool) DB::scalar(
        'SELECT archived_at = CAST(now() AS timestamptz(3)) FROM participants WHERE conversation_id = ? AND user_id = ?',
        [$cid, $me],
    ))->toBeTrue();
});

it('excludes archived conversations from the badge whether or not they are muted', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $me, 'cid' => $cid] = pair();
    ['token' => $bo, 'user' => $boUser] = signIn('bo@example.com', 'bo_carter');

    $other = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $boUser->id])
        ->json('conversation.id');
    acceptConversation($bo, $other)->assertNoContent();

    foreach (range(1, 4) as $i) {
        send($asha, $cid, "a{$i}")->assertCreated();
    }
    foreach (range(1, 3) as $i) {
        send($bo, $other, "b{$i}")->assertCreated();
    }

    expect(delta($ravi)['badge'])->toBe(7);

    astArchive($ravi, $other, true);

    // 4 + 3, less the archived 3.
    expect(delta($ravi)['badge'])->toBe(4);
});
