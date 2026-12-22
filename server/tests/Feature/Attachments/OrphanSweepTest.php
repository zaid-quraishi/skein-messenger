<?php

declare(strict_types=1);

use App\Models\Attachment;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Tests\Support\Media;
use Tests\Support\Sweeps;

beforeEach(function (): void {
    Storage::fake('local');
});

/** An unbound attachment of the given age, with its bytes on disk. */
function sweepFixture(string $ago = '25 hours', array $overrides = []): Attachment
{
    // `$overrides` FIRST: array union keeps the left operand's value for a duplicate key, so
    // the other order silently discards every override.
    return Sweeps::withFiles(Attachment::factory()->create($overrides + [
        'created_at' => now()->sub($ago),
    ]));
}

/** A file on disk with no row, aged past the reaper's grace window. */
function orphanFile(string $contents = 'orphaned', int $ageSeconds = 7200): string
{
    $uuid = (string) Str::uuid();
    $key = 'att/'.substr(str_replace('-', '', $uuid), 0, 2).'/'.$uuid;

    Sweeps::disk()->put($key, $contents);
    touch(Sweeps::disk()->path($key), time() - $ageSeconds);

    return $key;
}

it('leaves an unbound attachment one minute inside its window, and it still binds', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = sweepFixture(overrides: [
        'uploader_id' => $raviId,
        'created_at' => now()->subMinutes(23 * 60 + 59),
    ]);

    $this->artisan('skein:sweep-media')->assertSuccessful();

    expect(Attachment::query()->find($attachment->id))->not->toBeNull()
        ->and(Sweeps::disk()->exists($attachment->storage_key))->toBeTrue()
        ->and(Sweeps::disk()->exists($attachment->thumb_key))->toBeTrue();

    // The property that matters is not that the row survived but that the send it was uploaded
    // for still works.
    Media::send($ravi, $cid, $attachment->id)->assertStatus(201);
});

it('collects an unbound attachment one minute past its window, with both its files', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = sweepFixture(overrides: [
        'uploader_id' => $raviId,
        'created_at' => now()->subMinutes(24 * 60 + 1),
    ]);

    $storageKey = $attachment->storage_key;
    $thumbKey = $attachment->thumb_key;

    $this->artisan('skein:sweep-media')->assertSuccessful();

    // HARD-deleted, not tombstoned: an unbound attachment has no `seq`, no message and no
    // client that has ever heard of it, and keeping the row would burn its `upload_key`
    // against `attachments_upload_key_unique` forever.
    expect(Attachment::query()->find($attachment->id))->toBeNull()
        ->and(Sweeps::disk()->exists($storageKey))->toBeFalse()
        ->and(Sweeps::disk()->exists($thumbKey))->toBeFalse()
        ->and(Sweeps::liveBytes())->toBe(0);

    // And the send that never arrived, arriving now.
    Media::send($ravi, $cid, $attachment->id)
        ->assertStatus(404)
        ->assertJsonPath('error.code', 'attachment_not_found');

    expect(DB::table('messages')->where('conversation_id', $cid)->count())->toBe(0);
});

it('frees the upload key it collected, so the same photograph can be re-picked', function () {
    $attachment = sweepFixture();
    $key = $attachment->upload_key;
    $uploader = $attachment->uploader_id;

    $this->artisan('skein:sweep-media')->assertSuccessful();

    // The whole reason the row is removed rather than marked. A tombstoned row would answer
    // this with a 23505 on an attachment nobody can see.
    Attachment::factory()->create(['uploader_id' => $uploader, 'upload_key' => $key]);

    expect(Attachment::query()->where('upload_key', $key)->count())->toBe(1);
});

it('never collects a bound attachment, at any age', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);
    Sweeps::withFiles($attachment);
    Media::send($ravi, $cid, $attachment->id)->assertStatus(201);

    // Two years bound. Removing bound media is the BUDGET's job and follows the budget's
    // rules; this sweep collects only what was never claimed.
    DB::table('attachments')->where('id', $attachment->id)->update(['created_at' => now()->subYears(2)]);

    $this->artisan('skein:sweep-media')->assertSuccessful();

    expect(Attachment::query()->find($attachment->id))->not->toBeNull()
        ->and(Sweeps::disk()->exists($attachment->storage_key))->toBeTrue()
        ->and(Sweeps::disk()->exists($attachment->thumb_key))->toBeTrue();
});

it('resolves a bind and a collection to exactly one of the two sequential outcomes', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    // Two rows the sweep's SELECT is about to name. What separates them is the one thing the
    // DELETE re-states under the row lock: `message_id IS NULL`.
    $bound = sweepFixture(overrides: ['uploader_id' => $raviId]);
    $collected = sweepFixture(overrides: ['uploader_id' => $raviId]);

    // (a) THE BIND WINS. This is what a send that committed while the sweep was between its
    //    SELECT and its DELETE looks like from the sweep's side: eligible a moment ago, bound
    //    now. Written as a direct UPDATE rather than through the endpoint because the
    //    endpoint's own guard refuses to bind anything past the same 24-hour window, so a real
    //    send can never produce this row -- and the row lock, not the endpoint, is what this
    //    assertion is about.
    $message = DB::table('messages')->insertGetId([
        'conversation_id' => $cid,
        'sender_id' => $raviId,
        'seq' => 1,
        'rev' => 1,
        'type' => 'media',
        'client_id' => (string) Str::uuid(),
        'created_at' => now(),
    ]);

    DB::table('attachments')->where('id', $bound->id)->update(['message_id' => $message]);

    $this->artisan('skein:sweep-media')->assertSuccessful();

    // The bound one survived the DELETE's re-check; the other did not.
    expect(Attachment::query()->find($bound->id))->not->toBeNull()
        ->and(Sweeps::disk()->exists($bound->storage_key))->toBeTrue()
        ->and(Sweeps::disk()->exists($bound->thumb_key))->toBeTrue()
        ->and(Attachment::query()->find($collected->id))->toBeNull();

    // (b) THE COLLECTION WINS: the send that follows finds nothing, and leaves nothing behind.
    $before = Media::conversationState($cid);

    Media::send($ravi, $cid, $collected->id)
        ->assertStatus(404)
        ->assertJsonPath('error.code', 'attachment_not_found');

    expect(Media::conversationState($cid))->toBe($before);

    // No message pointing at removed bytes, and no bound attachment left without its original.
    foreach (DB::table('attachments')->whereNotNull('message_id')->get() as $row) {
        expect(Sweeps::disk()->exists($row->storage_key))->toBeTrue();
    }
});

it('re-runs harmlessly after an interruption, and reports no error for a file already gone', function () {
    $partial = sweepFixture();
    $rest = sweepFixture();

    // The shape an interrupted run leaves: one file unlinked, its row still there, the next
    // one untouched.
    Sweeps::disk()->delete($partial->storage_key);

    $this->artisan('skein:sweep-media')
        ->expectsOutputToContain('orphan_rows=2')
        ->assertSuccessful();

    expect(Attachment::query()->count())->toBe(0)
        ->and(Sweeps::disk()->allFiles('att'))->toBe([]);

    // And again over an empty store.
    $this->artisan('skein:sweep-media')
        ->expectsOutputToContain('orphan_rows=0 orphan_files=0 bytes_freed=0')
        ->assertSuccessful();

    expect($rest->id)->toBeGreaterThan(0);
});

it('deletes a file no row references once it is older than the grace window', function () {
    $orphan = orphanFile();

    $this->artisan('skein:sweep-media')
        ->expectsOutputToContain('orphan_files=1')
        ->assertSuccessful();

    expect(Sweeps::disk()->exists($orphan))->toBeFalse();
});

it('leaves a file written seconds ago alone, because that is an upload and not an orphan', function () {
    // The upload writes its bytes BEFORE its row commits -- the stored size and the processed
    // dimensions are not knowable until the bytes exist -- so a reaper with no mtime floor
    // deletes the file of an in-flight upload and turns a correct request into a 500.
    $inFlight = orphanFile('mid-upload', ageSeconds: 4);
    $aged = orphanFile('long dead');

    $this->artisan('skein:sweep-media')
        ->expectsOutputToContain('orphan_files=1')
        ->assertSuccessful();

    expect(Sweeps::disk()->exists($inFlight))->toBeTrue()
        ->and(Sweeps::disk()->exists($aged))->toBeFalse();
});

it('never collects a thumbnail whose original was reclaimed by eviction', function () {
    $attachment = Attachment::factory()->evicted()->create();

    Sweeps::disk()->put($attachment->thumb_key, 'the picture that outlives the original');
    touch(Sweeps::disk()->path($attachment->thumb_key), time() - 7200);

    $this->artisan('skein:sweep-media')
        ->expectsOutputToContain('orphan_files=0')
        ->assertSuccessful();

    expect(Sweeps::disk()->exists($attachment->thumb_key))->toBeTrue();
});

it('leaves a live original alone however old the file is', function () {
    $attachment = sweepFixture('10 minutes');

    touch(Sweeps::disk()->path($attachment->storage_key), time() - 86_400);
    touch(Sweeps::disk()->path($attachment->thumb_key), time() - 86_400);

    $this->artisan('skein:sweep-media')
        ->expectsOutputToContain('orphan_rows=0 orphan_files=0')
        ->assertSuccessful();

    expect(Sweeps::disk()->exists($attachment->storage_key))->toBeTrue()
        ->and(Sweeps::disk()->exists($attachment->thumb_key))->toBeTrue();
});

/* The evidence, and the arithmetic behind it */

it('counts bytes across both phases without double-counting a file', function () {
    $expired = sweepFixture();
    orphanFile();

    $log = Sweeps::logDuring(fn () => $this->artisan('skein:sweep-media')
        ->expectsOutputToContain('orphan_rows=1 orphan_files=1 bytes_freed=21')
        ->assertSuccessful());

    expect($log)->toContain('media.swept')
        ->and($log)->toContain('"orphan_rows":1')
        ->and($log)->toContain('"orphan_files":1')
        ->and($log)->toContain('"bytes_freed":21');

    // No storage key in the evidence: the line says how much and how many, never where
    // anyone's photograph lived.
    expect($log)->not->toContain((string) $expired->getRawOriginal('storage_key'))
        ->and(Sweeps::disk()->allFiles('att'))->toBe([]);
});

it('collects an unbound attachment that eviction already reclaimed, without failing on the absent original', function () {
    $attachment = Attachment::factory()->evicted()->create(['created_at' => now()->subDays(2)]);
    Sweeps::disk()->put($attachment->thumb_key, 'thumb');

    $this->artisan('skein:sweep-media')
        ->expectsOutputToContain('orphan_rows=1')
        ->assertSuccessful();

    expect(Attachment::query()->find($attachment->id))->toBeNull()
        ->and(Sweeps::disk()->exists($attachment->thumb_key))->toBeFalse();
});
