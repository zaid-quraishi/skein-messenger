<?php

declare(strict_types=1);

use App\Models\Attachment;
use App\Models\User;
use Illuminate\Contracts\Filesystem\Filesystem;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Tests\Support\Media;
use Tests\Support\Sweeps;

beforeEach(function (): void {
    Storage::fake('local');

    // Both waters set explicitly: `low_water_bytes` is DERIVED at config load, so overriding
    // only the budget would leave a 27 GB low water against a 1 MB high one -- a sweep that
    // empties the disk.
    config(['skein.media.budget_bytes' => 1_000_000, 'skein.media.low_water_bytes' => 900_000]);
});

/** A live attachment of the given size and age, with its bytes on disk. */
function evictionFixture(int $size, string $ago = '1 hour', string $kind = 'image', array $overrides = []): Attachment
{
    // `$overrides` FIRST: array union keeps the left operand's value for a duplicate key, so
    // the other order silently discards every override.
    return Sweeps::withFiles(Attachment::factory()->{$kind}()->create($overrides + [
        'size' => $size,
        'created_at' => now()->sub($ago),
    ]));
}

/* The budget, and what it refuses to do */

it('reclaims nothing below the high water, however old the oldest original is', function () {
    // 600,000 of a 1,000,000 budget -- 60%, the shape of a 24 GB store under a 30 GB budget --
    // and the oldest is three years old.
    $ancient = evictionFixture(200_000, '3 years');
    evictionFixture(200_000, '2 days');
    evictionFixture(200_000, '1 hour');

    $this->artisan('skein:evict-media')->assertSuccessful();

    expect(Sweeps::liveBytes())->toBe(600_000)
        ->and(Attachment::query()->whereNotNull('evicted_at')->count())->toBe(0);

    // Age alone evicted nothing. This is the whole difference between a budget and a retention
    // calendar.
    expect($ancient->fresh()->storage_key)->not->toBeNull()
        ->and(Sweeps::disk()->exists($ancient->storage_key))->toBeTrue();
});

it('runs on to the low water instead of stopping at the high water, and the next run reclaims nothing', function () {
    // Ten rows of 102,000 = 1,020,000, over the 1,000,000 high water. ONE reclamation puts the
    // total at 918,000 -- already under the high water and still over the low one, so a sweep
    // that stopped at the high water would leave 918,000 here and fail the assertion below.
    foreach (range(1, 10) as $n) {
        evictionFixture(102_000, "{$n} days");
    }

    $this->artisan('skein:evict-media')->assertSuccessful();

    expect(Sweeps::liveBytes())->toBe(816_000)
        ->and(Attachment::query()->whereNotNull('evicted_at')->count())->toBe(2);

    // Not merely "under the low water" -- it did not overshoot either. The loop stops at the
    // first total below 900,000, it does not evict to zero.
    expect(Sweeps::liveBytes())->toBeLessThan(900_000)
        ->and(Sweeps::liveBytes())->toBeGreaterThan(700_000);

    // The following hour. Below the high water, so nothing at all.
    $this->artisan('skein:evict-media')->assertSuccessful();

    expect(Sweeps::liveBytes())->toBe(816_000)
        ->and(Attachment::query()->whereNotNull('evicted_at')->count())->toBe(2);
});

it('reclaims strictly oldest-first, with neither size nor kind moving anything ahead', function () {
    config(['skein.media.budget_bytes' => 20_000_000, 'skein.media.low_water_bytes' => 1_000_000]);

    $voice = evictionFixture(40 * 1024, '3 days', 'voice');
    $video = evictionFixture(25 * 1024 * 1024, '2 days', 'video');
    $image = evictionFixture(2 * 1024 * 1024, '1 day');

    $log = Sweeps::logDuring(fn () => $this->artisan('skein:evict-media')->assertSuccessful());

    expect(Sweeps::liveBytes())->toBe(0);

    // The order is read off the per-attachment evidence lines, because all three markings
    // share the sweep's clock to the millisecond and `evicted_at` can therefore order nothing.
    $order = array_map(
        static fn (int $id): int => (int) strpos($log, '"attachment_id":'.$id),
        [$voice->id, $video->id, $image->id],
    );

    expect($order[0])->toBeGreaterThan(0)
        ->and($order[1])->toBeGreaterThan($order[0])
        ->and($order[2])->toBeGreaterThan($order[1]);

    // And the voice note in particular received no protection on account of being the smallest
    // thing on disk.
    expect($voice->fresh()->evicted_at)->not->toBeNull();
});

it('breaks a created_at tie on id, so the choice is never the planner s', function () {
    config(['skein.media.budget_bytes' => 1, 'skein.media.low_water_bytes' => 1]);

    // Same instant to the microsecond -- the burst-upload case. Without the `id` tiebreak the
    // sweep's choice would be whatever the scan returned.
    $at = now()->subDay();
    $first = evictionFixture(100_000, overrides: ['created_at' => $at]);
    $second = evictionFixture(100_000, overrides: ['created_at' => $at]);

    $log = Sweeps::logDuring(fn () => $this->artisan('skein:evict-media')->assertSuccessful());

    expect(strpos($log, '"attachment_id":'.$first->id))
        ->toBeLessThan(strpos($log, '"attachment_id":'.$second->id));
});

it('keeps the row, every metadata field, the thumbnail and the message', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);
    Sweeps::withFiles($attachment);

    $messageId = (int) Media::send($ravi, $cid, $attachment->id, d: ['body' => 'on the beach'])
        ->assertStatus(201)->json('d.message_id');

    DB::table('attachments')->where('id', $attachment->id)->update(['created_at' => now()->subYear()]);

    $before = DB::table('attachments')->find($attachment->id);
    $messageBefore = DB::table('messages')->find($messageId);

    config(['skein.media.budget_bytes' => 1, 'skein.media.low_water_bytes' => 1]);
    $this->artisan('skein:evict-media')->assertSuccessful();

    $after = DB::table('attachments')->find($attachment->id);

    // Exactly two columns moved.
    expect($after->storage_key)->toBeNull()
        ->and($after->evicted_at)->not->toBeNull();

    foreach (['id', 'message_id', 'uploader_id', 'upload_key', 'kind', 'thumb_key', 'mime', 'size', 'width', 'height', 'duration_ms', 'blurhash', 'created_at'] as $column) {
        expect($after->{$column})->toBe($before->{$column}, "eviction changed {$column}");
    }

    // The picture outlives the original -- a conversation shows a blurred image, not a grey
    // hole.
    expect(Sweeps::disk()->exists($after->thumb_key))->toBeTrue()
        ->and(Sweeps::disk()->exists($before->storage_key))->toBeFalse();

    // Same message, same seq, same caption, same rev.
    expect((array) DB::table('messages')->find($messageId))->toBe((array) $messageBefore);
});

it('changes no rev, no last_rev, no chat-list row and wakes no device across four hundred reclamations', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    send($ravi, $cid, 'a text message that predates the sweep')->assertStatus(201);

    $uploader = User::query()->firstOrFail();
    $conversationsBefore = DB::table('conversations')->orderBy('id')->get()->toArray();
    $messagesBefore = DB::table('messages')->orderBy('id')->get()->toArray();
    $devicesBefore = DB::table('devices')->orderBy('id')->get()->toArray();

    // Bulk-inserted rather than factory-built: four hundred is the number the task names and
    // the assertion is about what did NOT change, so the rows only have to exist and be live.
    $rows = [];

    foreach (range(1, 400) as $n) {
        $uuid = (string) Str::uuid();
        $key = 'att/'.substr(str_replace('-', '', $uuid), 0, 2).'/'.$uuid;

        $rows[] = [
            'message_id' => null,
            'uploader_id' => $uploader->id,
            'upload_key' => (string) Str::uuid(),
            'kind' => 'image',
            'storage_key' => $key,
            'thumb_key' => $key.'.t',
            'mime' => 'image/jpeg',
            'size' => 10_000,
            'width' => 800,
            'height' => 600,
            'blurhash' => 'LEHV6nWB2yk8pyo0adR*',
            'created_at' => now()->subDays(30 + $n),
        ];
    }

    DB::table('attachments')->insert($rows);

    $broadcasts = recordBroadcasts();

    config(['skein.media.budget_bytes' => 1, 'skein.media.low_water_bytes' => 1]);
    $this->artisan('skein:evict-media')->assertSuccessful();

    expect(Attachment::query()->whereNotNull('evicted_at')->count())->toBe(400)
        ->and(Sweeps::liveBytes())->toBe(0);

    // Eviction is storage reclamation, not a mutation of history: a client whose cursor was
    // current before the sweep is still current after it.
    expect(DB::table('conversations')->orderBy('id')->get()->toArray())->toEqual($conversationsBefore)
        ->and(DB::table('messages')->orderBy('id')->get()->toArray())->toEqual($messagesBefore)
        ->and(DB::table('devices')->orderBy('id')->get()->toArray())->toEqual($devicesBefore)
        ->and($broadcasts->sent)->toBe([]);
});

/* Deletion: unconditional, and it takes the thumbnail too */

it('reclaims a deleted message s attachment with its thumbnail, far below the high water', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $ancient = evictionFixture(100_000, '6 years');

    $attachment = Media::attachment($raviId, overrides: ['size' => 100_000]);
    Sweeps::withFiles($attachment);
    $thumbKey = $attachment->thumb_key;

    $messageId = (int) Media::send($ravi, $cid, $attachment->id)->assertStatus(201)->json('d.message_id');
    $this->withToken($ravi)->deleteJson("/api/v1/messages/{$messageId}")->assertOk();

    expect(Sweeps::liveBytes())->toBe(200_000);

    $this->artisan('skein:evict-media')->assertSuccessful();

    $reclaimed = DB::table('attachments')->find($attachment->id);

    // Content destroyed on request: BOTH keys, BOTH files.
    expect($reclaimed->storage_key)->toBeNull()
        ->and($reclaimed->thumb_key)->toBeNull()
        ->and($reclaimed->evicted_at)->not->toBeNull()
        ->and(Sweeps::disk()->exists($thumbKey))->toBeFalse();

    // ...and nothing else, because the budget was never over its high water.
    expect($ancient->fresh()->storage_key)->not->toBeNull()
        ->and(Sweeps::liveBytes())->toBe(100_000);

    // The tombstone itself is unchanged: reclamation is not a second deletion.
    expect(DB::table('messages')->find($messageId)->deleted_at)->not->toBeNull();
});

it('commits the marking before it unlinks the file', function () {
    $attachment = evictionFixture(2_000_000, '1 day');

    $observed = [];

    // The assertion lives inside the unlink.
    $spy = Mockery::mock(Filesystem::class);
    $spy->shouldReceive('delete')->andReturnUsing(function (string $key) use ($attachment, &$observed): bool {
        $observed[] = (array) DB::table('attachments')
            ->selectRaw('storage_key, evicted_at')
            ->where('id', $attachment->id)
            ->first();

        return true;
    });

    Storage::shouldReceive('disk')->with('local')->andReturn($spy);

    $this->artisan('skein:evict-media')->assertSuccessful();

    expect($observed)->toHaveCount(1)
        ->and($observed[0]['storage_key'])->toBeNull()
        ->and($observed[0]['evicted_at'])->not->toBeNull();
});

it('survives an unlink of a file that is already gone and leaves no row promising missing bytes', function () {
    $attachment = evictionFixture(2_000_000, '1 day');

    Sweeps::disk()->delete($attachment->storage_key);

    $this->artisan('skein:evict-media')->assertSuccessful();

    expect($attachment->fresh()->storage_key)->toBeNull()
        ->and($attachment->fresh()->evicted_at)->not->toBeNull();

    // The invariant that matters, stated over the whole table rather than over this row:
    // nothing claims a key whose file is missing.
    foreach (DB::table('attachments')->whereNotNull('storage_key')->get() as $row) {
        expect(Sweeps::disk()->exists($row->storage_key))->toBeTrue();
    }
});

it('skips a row another sweep already marked rather than counting it twice', function () {
    evictionFixture(2_000_000, '2 days');
    $racing = evictionFixture(2_000_000, '1 day');

    // Marked out from under the sweep, exactly as a concurrent run would leave it. The guard
    // is `AND storage_key IS NOT NULL`.
    DB::update(
        'UPDATE attachments SET storage_key = NULL, evicted_at = now() WHERE id = ?',
        [$racing->id],
    );

    $log = Sweeps::logDuring(fn () => $this->artisan('skein:evict-media')->assertSuccessful());

    // One reclamation, 2,000,000 bytes -- not two, and not four million.
    expect($log)->toContain('"attachments":1')
        ->and($log)->toContain('"bytes_freed":2000000')
        ->and($log)->not->toContain('"attachment_id":'.$racing->id);
});

it('writes a start line, a line per reclamation and a media.evicted line carrying no content', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $caption = 'SENTINEL-'.Str::upper(Str::random(24)).'-LEAK';

    $attachment = Media::attachment($raviId, overrides: ['size' => 2_000_000]);
    Sweeps::withFiles($attachment);
    Media::send($ravi, $cid, $attachment->id, d: ['body' => $caption])->assertStatus(201);

    DB::table('attachments')->where('id', $attachment->id)->update(['created_at' => now()->subYear()]);

    $log = Sweeps::logDuring(fn () => $this->artisan('skein:evict-media')->assertSuccessful());

    expect($log)->toContain('media.evict.started')
        ->and($log)->toContain('media.evict.reclaimed')
        ->and($log)->toContain('media.evicted');

    // The completion line: a non-zero bytes_freed, both waters, the resulting total.
    expect($log)->toContain('"bytes_freed":2000000')
        ->and($log)->toContain('"attachments":1')
        ->and($log)->toContain('"high_water":1000000')
        ->and($log)->toContain('"low_water":900000')
        ->and($log)->toContain('"used_bytes":0');

    // The per-attachment line: id, kind, size and age, and nothing else.
    expect($log)->toContain('"attachment_id":'.$attachment->id)
        ->and($log)->toContain('"kind":"image"')
        ->and($log)->toContain('"age_seconds":');

    // No caption, no storage key, no thumbnail key, no bytes.
    expect($log)->not->toContain($caption)
        ->and($log)->not->toContain((string) $attachment->getRawOriginal('storage_key'))
        ->and($log)->not->toContain((string) $attachment->getRawOriginal('thumb_key'));
});

it('logs media.evict.skipped with the measured total when the store is under budget', function () {
    evictionFixture(400_000, '5 years');

    $log = Sweeps::logDuring(fn () => $this->artisan('skein:evict-media')->assertSuccessful());

    expect($log)->toContain('media.evict.skipped')
        ->and($log)->toContain('"used_bytes":400000')
        ->and($log)->toContain('"high_water":1000000')
        ->and($log)->not->toContain('media.evict.reclaimed');
});

it('reports the same numbers on stdout that it writes to the log', function () {
    evictionFixture(2_000_000, '1 day');

    $this->artisan('skein:evict-media')
        ->expectsOutputToContain('attachments=1 bytes_freed=2000000 used_bytes=0 high_water=1000000 low_water=900000')
        ->assertSuccessful();
});

it('leaves an evicted attachment out of the budget entirely', function () {
    Attachment::factory()->evicted()->create(['size' => 5_000_000]);
    $live = evictionFixture(400_000, '1 day');

    $this->artisan('skein:evict-media')->assertSuccessful();

    expect(Sweeps::liveBytes())->toBe(400_000)
        ->and($live->fresh()->storage_key)->not->toBeNull();
});

it('counts no thumbnail against the budget', function () {
    // Ten rows whose thumbnails, if they were counted at all, would put the store over its
    // high water. `size` is the original alone.
    foreach (range(1, 10) as $n) {
        Sweeps::withFiles(Attachment::factory()->create([
            'size' => 90_000,
            'created_at' => now()->subDays($n),
        ]));
    }

    expect(Sweeps::disk()->allFiles('att'))->toHaveCount(20)
        ->and(Sweeps::liveBytes())->toBe(900_000);

    $this->artisan('skein:evict-media')->assertSuccessful();

    expect(Attachment::query()->whereNotNull('evicted_at')->count())->toBe(0)
        ->and(Sweeps::liveBytes())->toBe(900_000);
});

it('stops when nothing is left to reclaim rather than looping forever', function () {
    // A low water no reclamation can reach: the store is emptied and the loop ends on the
    // empty select rather than on the arithmetic.
    config(['skein.media.budget_bytes' => 1, 'skein.media.low_water_bytes' => 1]);

    evictionFixture(100_000, '1 day');
    evictionFixture(100_000, '2 days');

    $this->artisan('skein:evict-media')->assertSuccessful();

    expect(Sweeps::liveBytes())->toBe(0)
        ->and(Attachment::query()->whereNotNull('evicted_at')->count())->toBe(2);
});
