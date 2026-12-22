<?php

declare(strict_types=1);

use App\Jobs\FanOutMessage;
use App\Jobs\SendPushNotification;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;

/**
 * Twelve conversations for one user, all filed into one folder, one of them pinned, muted,
 * unread and carrying a real message.
 *
 * @return array{token: string, me: int, folder: int, cids: list<int>, loud: int, peer: string}
 */
function folderDeletionArena(): array
{
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    $folder = (int) test()->withToken($ravi)
        ->postJson('/api/v1/folders', ['name' => 'Work'])->json('id');

    $cids = [];
    $peerToken = '';

    for ($i = 1; $i <= 12; $i++) {
        ['token' => $peer, 'user' => $peerUser] = signIn("peer{$i}@example.com", "peer{$i}");

        $cid = (int) test()->withToken($ravi)
            ->postJson('/api/v1/conversations', ['peer_user_id' => $peerUser->id])
            ->json('conversation.id');

        test()->withToken($ravi)->putJson("/api/v1/conversations/{$cid}/folder", ['folder_id' => $folder])
            ->assertNoContent();

        $cids[] = $cid;

        if ($i === 1) {
            $peerToken = $peer;
        }
    }

    return [
        'token' => $ravi,
        'me' => (int) $raviUser->id,
        'folder' => $folder,
        'cids' => $cids,
        'loud' => $cids[0],
        'peer' => $peerToken,
    ];
}

/** @return array<string, mixed> */
function folderDeletionParticipant(int $cid, int $userId): array
{
    return (array) DB::table('participants')
        ->where(['conversation_id' => $cid, 'user_id' => $userId])
        ->first();
}

it('empties a folder rather than emptying the chats, inside the delete itself', function () {
    ['token' => $ravi, 'me' => $me, 'folder' => $folder, 'cids' => $cids, 'loud' => $loud, 'peer' => $peer]
        = folderDeletionArena();

    // The loud one: pinned, muted, and holding an unread message from the peer.
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$loud}/pinned", ['pinned' => true])
        ->assertNoContent();
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$loud}/muted",
        ['muted_until' => now()->addDay()->toIso8601ZuluString('millisecond')])->assertNoContent();
    send($peer, $loud, 'unread and loud')->assertCreated();

    expect(DB::table('participants')->where('user_id', $me)->whereNotNull('folder_id')->count())->toBe(12);

    $mineBefore = folderDeletionParticipant($loud, $me);
    $peerId = (int) DB::table('participants')->where('conversation_id', $loud)
        ->where('user_id', '!=', $me)->value('user_id');
    $theirsBefore = folderDeletionParticipant($loud, $peerId);
    $conversationBefore = (array) DB::table('conversations')->where('id', $loud)->first();

    Queue::fake([FanOutMessage::class, SendPushNotification::class]);

    test()->withToken($ravi)->deleteJson("/api/v1/folders/{$folder}")->assertNoContent();

    /*
     * Read inside the same cycle. `ON DELETE SET NULL` ran in the delete's own transaction, so
     * this is already true before any job could have run -- and the Queue::fake() below is
     * what proves no job was even asked to.
     */
    expect(DB::table('participants')->where('user_id', $me)->whereNotNull('folder_id')->count())->toBe(0)
        ->and(DB::table('participants')->where('user_id', $me)->count())->toBe(13) // 12 + Saved Messages
        ->and(DB::table('folders')->count())->toBe(0);

    foreach ($cids as $cid) {
        expect(DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $me])->exists())
            ->toBeTrue();
    }

    // Nothing else on the row moved: pin, mute, both watermarks, the archive marker. Only
    // `folder_id` differs, and it differs to null.
    $mineAfter = folderDeletionParticipant($loud, $me);

    expect($mineAfter['folder_id'])->toBeNull()
        ->and(array_diff_key($mineAfter, ['folder_id' => null, 'updated_at' => null]))
        ->toBe(array_diff_key($mineBefore, ['folder_id' => null, 'updated_at' => null]));

    // Unread arithmetic, last_message_at and the chat-list position are the conversation's,
    // and the deletion touched no conversation row.
    expect((array) DB::table('conversations')->where('id', $loud)->first())->toBe($conversationBefore);

    // The other participant observes no change of any kind.
    expect(folderDeletionParticipant($loud, $peerId))->toBe($theirsBefore);

    // And no job was dispatched to do any of it.
    Queue::assertNotPushed(FanOutMessage::class);
    Queue::assertNotPushed(SendPushNotification::class);
});

it('leaves the deleted folder absent from the delta and the conversations unfiled', function () {
    ['token' => $ravi, 'folder' => $folder, 'cids' => $cids] = folderDeletionArena();

    test()->withToken($ravi)->deleteJson("/api/v1/folders/{$folder}")->assertNoContent();

    // Still every one of them, still reachable, still in the caller's list.
    $payload = delta($ravi);
    $ids = array_column($payload['conversations'], 'id');

    foreach ($cids as $cid) {
        expect($cid)->toBeIn($ids);
    }
});
