<?php

declare(strict_types=1);

use App\Actions\Users\SweepSavedMessages;
use Illuminate\Support\Facades\DB;

function savedMessagesConversationId(int $userId): int
{
    return (int) DB::table('conversations')
        ->where('dm_lo_user_id', $userId)
        ->where('dm_hi_user_id', $userId)
        ->value('id');
}

it('erases a deleted account\'s Saved Messages with no dispatch at all, through the scheduled sweep alone', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    $cid = savedMessagesConversationId((int) $raviUser->id);

    $ids = [
        (int) send($ravi, $cid, 'first note to self')->json('d.message_id'),
        (int) send($ravi, $cid, 'second note to self')->json('d.message_id'),
        (int) send($ravi, $cid, 'third note to self')->json('d.message_id'),
    ];

    // `deleted_at` set directly -- NOT through `DeleteAccount::handle()` and NOT through
    // anything that dispatches `EraseSavedMessages`. The claim under test is that the sweep
    // finds this account on its own.
    DB::update('UPDATE users SET deleted_at = now() WHERE id = :id', ['id' => $raviUser->id]);

    $counts = app(SweepSavedMessages::class)->handle();

    expect($counts['due'])->toBeGreaterThanOrEqual(3)
        ->and($counts['swept'])->toBeGreaterThanOrEqual(3)
        ->and($counts['failed'])->toBe(0);

    foreach ($ids as $id) {
        $row = DB::table('messages')->where('id', $id)->first();

        expect($row->deleted_at)->not->toBeNull()
            ->and($row->body)->toBeNull();
    }
});

it('leaves a LIVE account\'s Saved Messages alone', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    $cid = savedMessagesConversationId((int) $raviUser->id);

    $id = (int) send($ravi, $cid, 'keep me')->json('d.message_id');

    app(SweepSavedMessages::class)->handle();

    expect(DB::table('messages')->where('id', $id)->value('deleted_at'))->toBeNull();
});

it('is a provable no-op on a second run over rows it has already erased', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    $cid = savedMessagesConversationId((int) $raviUser->id);

    send($ravi, $cid, 'once')->assertStatus(201);

    DB::update('UPDATE users SET deleted_at = now() WHERE id = :id', ['id' => $raviUser->id]);

    app(SweepSavedMessages::class)->handle();
    $second = app(SweepSavedMessages::class)->handle();

    expect($second['due'])->toBe(0)
        ->and($second['swept'])->toBe(0);
});
