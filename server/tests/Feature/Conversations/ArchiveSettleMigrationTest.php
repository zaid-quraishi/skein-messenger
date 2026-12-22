<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;

function settleRow(int $cid, int $userId): object
{
    return DB::table('participants')->where(['conversation_id' => $cid, 'user_id' => $userId])->first();
}

it('clears exactly the markers the old rule had already un-archived, and bumps their delta position', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $me, 'asha_id' => $her, 'cid' => $kept] = pair();
    ['token' => $bo, 'user' => $boUser] = signIn('bo@example.com', 'bo_carter');

    $settled = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $boUser->id])
        ->json('conversation.id');
    acceptConversation($bo, $settled)->assertNoContent();

    // Kept: archived after its newest message, so the old rule showed it archived and the new
    // rule must too.
    send($asha, $kept, 'the reason I archive this')->assertCreated();
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$kept}/archived", ['archived' => true])
        ->assertNoContent();

    // Settled: archived, and then a message arrived after the marker. The old rule showed it
    // un-archived. `now()` is the frozen transaction timestamp under RefreshDatabase, so the
    // marker is moved back to make "after" real.
    test()->withToken($ravi)->putJson("/api/v1/conversations/{$settled}/archived", ['archived' => true])
        ->assertNoContent();
    DB::update(
        "UPDATE participants SET archived_at = archived_at - interval '1 minute' WHERE conversation_id = ? AND user_id = ?",
        [$settled, $me],
    );
    send($bo, $settled, 'and here I am again')->assertCreated();

    // Every row's delta position moved back, so a bump is observable.
    DB::update("UPDATE participants SET updated_at = now() - interval '1 hour'");

    $keptBefore = settleRow($kept, $me);
    $herBefore = settleRow($kept, $her);

    $migration = require database_path('migrations/2026_09_23_100000_add_marked_unread_and_settle_archive.php');

    $migration->down();
    $migration->up();

    $keptAfter = settleRow($kept, $me);
    $settledAfter = settleRow($settled, $me);

    expect($keptAfter->archived_at)->not->toBeNull()
        ->and($keptAfter->archived_at)->toBe($keptBefore->archived_at)
        ->and($keptAfter->updated_at)->toBe($keptBefore->updated_at)
        // The settled row: marker gone, and its delta position moved to now so every device's
        // next delta re-delivers it.
        ->and($settledAfter->archived_at)->toBeNull()
        ->and((bool) DB::scalar(
            'SELECT updated_at = now() FROM participants WHERE conversation_id = ? AND user_id = ?',
            [$settled, $me],
        ))->toBeTrue()
        // A row with no marker is untouched.
        ->and(settleRow($kept, $her)->updated_at)->toBe($herBefore->updated_at);

    // The flag column: boolean, never null, false by default.
    $column = DB::selectOne(<<<'SQL'
        SELECT data_type, is_nullable, column_default FROM information_schema.columns
         WHERE table_name = 'participants' AND column_name = 'marked_unread'
    SQL);

    expect($column->data_type)->toBe('boolean')
        ->and($column->is_nullable)->toBe('NO')
        ->and($column->column_default)->toBe('false')
        ->and(DB::table('participants')->where('marked_unread', true)->count())->toBe(0);
});
