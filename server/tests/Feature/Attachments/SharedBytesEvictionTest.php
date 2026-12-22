<?php

declare(strict_types=1);

use App\Models\Attachment;
use Illuminate\Contracts\Filesystem\Filesystem;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Tests\Support\Download;
use Tests\Support\Media;
use Tests\Support\Sweeps;

beforeEach(function (): void {
    Storage::fake('local');

    // The same 1,000,000 / 900,000 scaling `EvictionTest` uses. Both waters explicitly:
    // `low_water_bytes` is derived at config load.
    config(['skein.media.budget_bytes' => 1_000_000, 'skein.media.low_water_bytes' => 900_000]);
});

/**
 * One file, `$forwards + 1` bound rows over it, each in a conversation Ravi belongs to -- so a
 * download of every one of them is a legitimate request.
 *
 * Built through the real endpoints rather than by cloning a factory row: the subject is what
 * `DeriveAttachment` actually writes, and a hand-built fixture would be a second opinion about
 * that.
 *
 * @return array{ravi: string, ids: list<int>, source: Attachment, messages: list<int>}
 */
function sharedFile(int $forwards = 2, int $size = 2_000_000, string $sourceAge = '1 day'): array
{
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $source = Sweeps::withFiles(Media::attachment($raviId, overrides: ['size' => $size]));

    $messages = [(int) Media::send($ravi, $cid, $source->id)->assertStatus(201)->json('d.message_id')];
    $ids = [(int) $source->id];

    foreach (range(1, $forwards) as $n) {
        ['user' => $peer] = signIn("peer{$n}@example.com", "peer_{$n}", "Pixel {$n}");

        $destination = (int) test()->withToken($ravi)
            ->postJson('/api/v1/conversations', ['peer_user_id' => $peer->id])
            ->json('conversation.id');

        $derived = (int) Media::derive($ravi, $source->id)->assertStatus(201)->json('attachment.id');

        $messages[] = (int) Media::send($ravi, $destination, $derived)->assertStatus(201)->json('d.message_id');
        $ids[] = $derived;
    }

    // Aged after the sends, so the derives happen against a live source.
    DB::table('attachments')->whereIn('id', $ids)->update(['created_at' => now()->sub($sourceAge)]);

    return ['ravi' => $ravi, 'ids' => $ids, 'source' => $source, 'messages' => $messages];
}

/* The measurement: bytes counted where they exist */

it('counts a forwarded photograph once and does not begin reclaiming below the real high water', function () {
    // 400,000 bytes, three rows. Summed over rows that is 1,200,000 -- over the 1,000,000 high
    // water, so the old arithmetic would evict here. Summed over distinct keys it is 400,000:
    // 40% of budget, and nothing to do.
    ['ids' => $ids] = sharedFile(size: 400_000, sourceAge: '3 years');

    expect(Sweeps::liveBytes())->toBe(400_000);

    $log = Sweeps::logDuring(fn () => test()->artisan('skein:evict-media')->assertSuccessful());

    // The trigger point is unchanged by the forwarding, and no history was reclaimed to free
    // space that was never occupied.
    expect($log)->toContain('media.evict.skipped')
        ->and($log)->toContain('"used_bytes":400000')
        ->and(Attachment::query()->whereNotNull('evicted_at')->count())->toBe(0);

    foreach ($ids as $id) {
        expect(Media::row($id)->storage_key)->not->toBeNull();
    }
});

/* The marking: every row over the file, in one pass */

it('marks all three rows in one pass, frees the bytes once and names every id in the log', function () {
    ['ravi' => $ravi, 'ids' => $ids, 'source' => $source] = sharedFile();

    $storageKey = (string) $source->getRawOriginal('storage_key');
    $thumbKey = (string) $source->getRawOriginal('thumb_key');

    expect(Sweeps::liveBytes())->toBe(2_000_000);

    $log = Sweeps::logDuring(fn () => test()->artisan('skein:evict-media')->assertSuccessful());

    // ONE reclamation of ONE file's worth of bytes -- not three, and not six million.
    expect($log)->toContain('"attachments":1')
        ->and($log)->toContain('"bytes_freed":2000000')
        ->and($log)->toContain('"used_bytes":0')
        ->and(substr_count($log, 'media.evict.reclaimed'))->toBe(1);

    // The evidence names every row that went dark, so the log reconciles against the disk
    // rather than against a row count.
    foreach ($ids as $id) {
        expect($log)->toContain((string) $id);

        $row = Media::row($id);

        expect($row->storage_key)->toBeNull()
            ->and($row->evicted_at)->not->toBeNull()
            ->and($row->thumb_key)->toBe($thumbKey);
    }

    expect(Sweeps::disk()->exists($storageKey))->toBeFalse()
        ->and(Sweeps::disk()->exists($thumbKey))->toBeTrue()
        ->and(Sweeps::liveBytes())->toBe(0);

    // The property all of the above is a proxy for: EVERY one of the three answers the honest
    // gone-error. Not one of them fails unexpectedly.
    foreach ($ids as $id) {
        Download::original($ravi, $id)
            ->assertStatus(410)
            ->assertJsonPath('error.code', 'attachment_evicted');

        Download::thumb($ravi, $id)->assertOk();
    }
});

it('unlinks the shared file exactly once', function () {
    ['source' => $source] = sharedFile();

    $deleted = [];

    // Counted from inside the unlink, because "once" is a claim about the calls and no
    // end-state assertion can distinguish one delete from three.
    $spy = Mockery::mock(Filesystem::class);
    $spy->shouldReceive('delete')->andReturnUsing(function (string $key) use (&$deleted): bool {
        $deleted[] = $key;

        return true;
    });

    Storage::shouldReceive('disk')->with('local')->andReturn($spy);

    test()->artisan('skein:evict-media')->assertSuccessful();

    expect($deleted)->toBe([(string) $source->getRawOriginal('storage_key')]);
});

/* Deletion is a statement about one message, never about somebody else's */

it('leaves the original s bytes and thumbnail intact when the forward is deleted', function () {
    ['ravi' => $ravi, 'ids' => $ids, 'source' => $source, 'messages' => $messages] = sharedFile(
        forwards: 1,
        size: 100_000,
    );

    [$sourceId, $forwardId] = $ids;
    [$sourceMessage, $forwardMessage] = $messages;

    $storageKey = (string) $source->getRawOriginal('storage_key');
    $thumbKey = (string) $source->getRawOriginal('thumb_key');

    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$forwardMessage}")->assertOk();

    test()->artisan('skein:evict-media')->assertSuccessful();

    // My delete destroyed my message. It did not reach into a conversation I am not in and
    // take somebody else's photograph -- nor, which is the half a key-scoped `MARK_DESTROYED`
    // gets wrong without its guard, their thumbnail.
    $original = Media::row($sourceId);

    expect($original->storage_key)->toBe($storageKey)
        ->and($original->thumb_key)->toBe($thumbKey)
        ->and($original->evicted_at)->toBeNull()
        ->and(Sweeps::disk()->exists($storageKey))->toBeTrue()
        ->and(Sweeps::disk()->exists($thumbKey))->toBeTrue();

    Download::original($ravi, $sourceId)->assertOk();

    // The tombstoned forward's own row is still live over those bytes, and that is correct:
    // the bytes are retained until nothing living names them, and its message is a tombstone
    // so nobody can reach them through it anyway.
    expect(Media::row($forwardId)->storage_key)->toBe($storageKey);

    // Now the last live message over the file goes too.
    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$sourceMessage}")->assertOk();

    test()->artisan('skein:evict-media')->assertSuccessful();

    foreach ([$sourceId, $forwardId] as $id) {
        $row = Media::row($id);

        // Content destroyed on request: both keys, on every row over the file.
        expect($row->storage_key)->toBeNull()
            ->and($row->thumb_key)->toBeNull()
            ->and($row->evicted_at)->not->toBeNull();
    }

    expect(Sweeps::disk()->exists($storageKey))->toBeFalse()
        ->and(Sweeps::disk()->exists($thumbKey))->toBeFalse();
});

it('terminates rather than looping on a tombstoned row a live message still shares', function () {
    // The candidate query prunes what `MARK_DESTROYED`'s guard would refuse. A sweep that only
    // guarded would re-select this row on every pass, forever; this test is a timeout if that
    // regresses.
    ['ravi' => $ravi, 'messages' => $messages] = sharedFile(forwards: 1, size: 100_000);

    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$messages[1]}")->assertOk();

    $log = Sweeps::logDuring(fn () => test()->artisan('skein:evict-media')->assertSuccessful());

    expect($log)->not->toContain('media.evict.reclaimed')
        ->and(Attachment::query()->whereNotNull('evicted_at')->count())->toBe(0);
});

/* Sharing bytes never protects them from the budget */

it('does not let a recent forward move shared bytes later in the oldest-first order', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    // The old file, forwarded a moment ago: two rows, one key, and its group's position must
    // be its OLDEST member's.
    $old = Sweeps::withFiles(Media::attachment($raviId, overrides: ['size' => 600_000]));
    Media::send($ravi, $cid, $old->id)->assertStatus(201);

    ['user' => $peer] = signIn('peer1@example.com', 'peer_1', 'Pixel 1');

    $destination = (int) test()->withToken($ravi)
        ->postJson('/api/v1/conversations', ['peer_user_id' => $peer->id])
        ->json('conversation.id');

    $forward = (int) Media::derive($ravi, $old->id)->assertStatus(201)->json('attachment.id');
    Media::send($ravi, $destination, $forward)->assertStatus(201);

    DB::table('attachments')->where('id', $old->id)->update(['created_at' => now()->subDays(6)]);
    DB::table('attachments')->where('id', $forward)->update(['created_at' => now()->subMinute()]);

    // Newer than the original, older than the forward. Under a `GROUP BY` with
    // `max(created_at)` the shared group would sort AFTER this row and this would be reclaimed
    // instead.
    $newer = Sweeps::withFiles(Attachment::factory()->create([
        'size' => 600_000,
        'created_at' => now()->subDays(3),
    ]));

    // 1,200,000 over a 1,000,000 high water; one reclamation takes it to 600,000, under the
    // 900,000 low water. Exactly one file goes.
    expect(Sweeps::liveBytes())->toBe(1_200_000);

    test()->artisan('skein:evict-media')->assertSuccessful();

    expect(Media::row((int) $old->id)->storage_key)->toBeNull()
        ->and(Media::row($forward)->storage_key)->toBeNull()
        ->and(Media::row((int) $newer->id)->storage_key)->not->toBeNull();
});
