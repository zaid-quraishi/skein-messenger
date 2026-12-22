<?php

declare(strict_types=1);

use App\Actions\Messaging\DeleteMessage;
use App\Actions\Messaging\SweepExpired;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Tests\Feature\Attachments\MediaFixtures as Fx;
use Tests\Support\Media;

function sweepSetTimer(string $token, int $cid, ?int $seconds): void
{
    test()->withToken($token)->putJson("/api/v1/conversations/{$cid}/disappear", ['seconds' => $seconds])
        ->assertNoContent();
}

function sweepBackdate(int $messageId): void
{
    DB::update(
        "UPDATE message_expiries SET expires_at = now() - interval '1 second' WHERE message_id = ?",
        [$messageId],
    );
}

function sweepRun(): array
{
    return app(SweepExpired::class)->handle();
}

function sweepRowCount(string $table, int $messageId): int
{
    return (int) DB::scalar("SELECT count(*) FROM {$table} WHERE message_id = ?", [$messageId]);
}

it('truly deletes a due message: body, sidecars, stamp — and broadcasts the same msg.delete', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();
    sweepSetTimer($ravi, $cid, 86_400);

    $id = (int) send($ravi, $cid, 'this will not be here tomorrow')->json('d.message_id');
    react($asha, $id, "\u{1F44D}")->assertOk();
    test()->withToken($asha)->putJson("/api/v1/messages/{$id}/star")->assertNoContent();
    test()->withToken($ravi)->putJson("/api/v1/messages/{$id}/pin")->assertOk();

    $revBefore = (int) DB::scalar('SELECT rev FROM messages WHERE id = ?', [$id]);
    sweepBackdate($id);

    $recorder = recordBroadcasts();
    $counts = sweepRun();

    expect($counts['swept'])->toBe(1)->and($counts['failed'])->toBe(0);

    $row = DB::selectOne('SELECT body, deleted_at, rev, seq FROM messages WHERE id = ?', [$id]);
    expect($row->body)->toBeNull()
        ->and($row->deleted_at)->not->toBeNull()
        // The row SURVIVES — a tombstone, never a hole in `seq`.
        ->and((int) $row->rev)->toBeGreaterThan($revBefore);

    // Not held: every sidecar family, and the stamp itself.
    foreach (['reactions', 'message_stars', 'message_pins', 'message_expiries'] as $table) {
        expect(sweepRowCount($table, $id))->toBe(0, "{$table} must not survive the sweep");
    }

    // One wire, the manual delete's: msg.delete with the tombstone's rev.
    $frames = array_map(fn (array $sent) => ltrim((string) $sent['event'], '.'), $recorder->sent);
    expect($frames)->toContain('msg.delete');
});

it('truly deletes an expired poll: the question, the options, and every vote', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();
    sweepSetTimer($ravi, $cid, 86_400);

    $id = (int) test()->withToken($ravi)->postJson("/api/v1/conversations/{$cid}/messages", [
        'v' => 1, 't' => 'msg.send', 'client_id' => (string) Str::uuid(),
        'cid' => (string) $cid,
        'd' => ['type' => 'poll', 'body' => 'Chai or coffee?', 'poll' => ['options' => ['Chai', 'Coffee']]],
    ])->assertCreated()->json('d.message_id');

    test()->withToken($asha)->putJson("/api/v1/messages/{$id}/vote", ['options' => [0]])->assertOk();

    sweepBackdate($id);
    expect(sweepRun()['swept'])->toBe(1);

    expect(DB::scalar('SELECT body FROM messages WHERE id = ?', [$id]))->toBeNull();
    foreach (['polls', 'poll_votes', 'message_expiries'] as $table) {
        expect(sweepRowCount($table, $id))->toBe(0, "{$table} must not survive the sweep");
    }
});

it('leaves a not-yet-due stamp untouched, and a second run finds nothing', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();
    sweepSetTimer($ravi, $cid, 86_400);

    $due = (int) send($ravi, $cid, 'due')->json('d.message_id');
    $notYet = (int) send($ravi, $cid, 'not yet')->json('d.message_id');
    sweepBackdate($due);

    expect(sweepRun())->toMatchArray(['due' => 1, 'swept' => 1, 'failed' => 0]);

    expect(DB::scalar('SELECT body FROM messages WHERE id = ?', [$notYet]))->toBe('not yet')
        ->and(sweepRowCount('message_expiries', $notYet))->toBe(1);

    // Idempotence is structural: the tombstone removed the worklist row.
    expect(sweepRun())->toMatchArray(['due' => 0, 'swept' => 0]);
});

it('never revisits a message deleted by hand before its time came', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();
    sweepSetTimer($ravi, $cid, 86_400);

    $id = (int) send($ravi, $cid, 'deleted first')->json('d.message_id');
    expect(sweepRowCount('message_expiries', $id))->toBe(1);

    // The manual delete clears the stamp INSIDE its own transaction.
    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();
    expect(sweepRowCount('message_expiries', $id))->toBe(0);

    expect(sweepRun()['due'])->toBe(0);
});

it('expires the original of a forwarded attachment without touching the forward', function () {
    Storage::fake('local');

    ['ravi' => $ravi, 'cid' => $cid] = pair();
    sweepSetTimer($ravi, $cid, 86_400);

    $sourceId = (int) Fx::post($ravi, Fx::meta('image'), Fx::upload(Fx::jpeg(200, 150), 'p.jpg'), Fx::thumb())
        ->assertCreated()->json('attachment.id');
    $original = (int) Media::send($ravi, $cid, $sourceId)->assertCreated()->json('d.message_id');

    // Forwarding re-references the bytes: derive + ordinary send, two rows, one file. The
    // forward is sent after the timer is cleared, so only the original is stamped.
    sweepSetTimer($ravi, $cid, null);
    $derivedId = (int) Media::derive($ravi, $sourceId)->assertCreated()->json('attachment.id');
    $forward = (int) Media::send($ravi, $cid, $derivedId)->assertCreated()->json('d.message_id');

    sweepBackdate($original);
    expect(sweepRun()['swept'])->toBe(1);

    // The original is a tombstone; the forward lives, its attachment row intact and its
    // storage_key still naming the shared bytes.
    expect(DB::scalar('SELECT deleted_at FROM messages WHERE id = ?', [$original]))->not->toBeNull()
        ->and(DB::scalar('SELECT deleted_at FROM messages WHERE id = ?', [$forward]))->toBeNull()
        ->and(Media::row($derivedId)->storage_key)->toBe(Media::row($sourceId)->storage_key);
});

it('answers null from expire() for a tombstone, so a raced sweep is a skip and never a page', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();
    sweepSetTimer($ravi, $cid, 86_400);

    $id = (int) send($ravi, $cid, 'gone before due')->json('d.message_id');
    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    // The classify branch of the race: the manual delete already committed. (The guarded-write
    // branch — a delete committing INSIDE expire()'s window — is not deterministically
    // drivable here; expire()'s ApiException catch is its guard, and this asserts the contract
    // both branches share: null.)
    expect(app(DeleteMessage::class)->expire($id))->toBeNull();
});
