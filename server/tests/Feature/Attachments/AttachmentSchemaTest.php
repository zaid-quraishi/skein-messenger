<?php

declare(strict_types=1);

use App\Models\Attachment;
use App\Models\User;
use Illuminate\Database\QueryException;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

/*
 * The attachments table's constraints
 *
 * Each CHECK on this table exists because some future code path could otherwise commit a row
 * the rest of the system cannot render or account for. None of them is reachable through
 * today's validators -- that is the point. They are the assertion that survives a writer who
 * skips the validator, and this file is what stops one of them being "simplified" away by
 * someone who observes, correctly, that nothing currently violates it.
 *
 * Every insert here is RAW.
 */

/** @param array<string, mixed> $overrides */
function attachmentRow(int $uploaderId, array $overrides = []): array
{
    $uuid = (string) Str::uuid();

    return array_merge([
        'message_id' => null,
        'uploader_id' => $uploaderId,
        'upload_key' => (string) Str::uuid(),
        'kind' => 'image',
        'storage_key' => 'att/ab/'.$uuid,
        'thumb_key' => 'att/ab/'.$uuid.'.t',
        'mime' => 'image/jpeg',
        'size' => 486_112,
        'width' => 2048,
        'height' => 2731,
        'duration_ms' => null,
        'blurhash' => 'LEHV6nWB2yk8pyo0adR*',
        'evicted_at' => null,
    ], $overrides);
}

/** @param array<string, mixed> $row */
function insertAttachmentRow(array $row): void
{
    DB::transaction(fn () => DB::table('attachments')->insert($row));
}

it('refuses an eviction that leaves the storage key in place', function () {
    $uploader = User::factory()->create();

    expect(fn () => insertAttachmentRow(attachmentRow((int) $uploader->id, [
        'evicted_at' => now(),
        // ...and storage_key still set, from the base row.
    ])))->toThrow(QueryException::class, 'attachments_evicted_has_no_key');
});

it('refuses a cleared storage key with no eviction timestamp', function () {
    $uploader = User::factory()->create();

    expect(fn () => insertAttachmentRow(attachmentRow((int) $uploader->id, [
        'storage_key' => null,
        'evicted_at' => null,
    ])))->toThrow(QueryException::class, 'attachments_evicted_has_no_key');
});

it('accepts an eviction that clears the key and stamps the time together', function () {
    $uploader = User::factory()->create();

    insertAttachmentRow(attachmentRow((int) $uploader->id, [
        'storage_key' => null,
        'evicted_at' => now(),
    ]));

    $row = DB::table('attachments')->sole();

    expect($row->storage_key)->toBeNull();
    expect($row->evicted_at)->not->toBeNull();
    // The whole retention split in one assertion: the picture outlives the original, because
    // `thumb_key` is a column the eviction UPDATE never names.
    expect($row->thumb_key)->not->toBeNull();
});

/*
 * The two shape constraints
 *
 * A client lays a media bubble out from the sync batch alone -- the aspect box from
 * width/height, the running time from duration_ms -- before it fetches a byte. A row missing
 * them is a bubble that cannot be drawn, arriving on the one path that has no way to ask for
 * more.
 */

it('refuses an image with no dimensions', function () {
    $uploader = User::factory()->create();

    expect(fn () => insertAttachmentRow(attachmentRow((int) $uploader->id, [
        'width' => null,
    ])))->toThrow(QueryException::class, 'attachments_visual_has_dimensions');
});

it('refuses a video with no duration', function () {
    $uploader = User::factory()->create();

    expect(fn () => insertAttachmentRow(attachmentRow((int) $uploader->id, [
        'kind' => 'video',
        'mime' => 'video/mp4',
        'duration_ms' => null,
    ])))->toThrow(QueryException::class, 'attachments_timed_has_duration');
});

it('refuses a voice note with no duration', function () {
    $uploader = User::factory()->create();

    expect(fn () => insertAttachmentRow(attachmentRow((int) $uploader->id, [
        'kind' => 'voice',
        'mime' => 'audio/ogg',
        'width' => null,
        'height' => null,
        'blurhash' => null,
        'duration_ms' => null,
    ])))->toThrow(QueryException::class, 'attachments_timed_has_duration');
});

it('lets a document and a voice note carry no dimensions', function () {
    $uploader = User::factory()->create();

    insertAttachmentRow(attachmentRow((int) $uploader->id, [
        'kind' => 'document',
        'mime' => 'application/pdf',
        'width' => null,
        'height' => null,
        'blurhash' => null,
        'thumb_key' => null,
    ]));

    insertAttachmentRow(attachmentRow((int) $uploader->id, [
        'kind' => 'voice',
        'mime' => 'audio/ogg',
        'width' => null,
        'height' => null,
        'blurhash' => null,
        'thumb_key' => null,
        'duration_ms' => 90_000,
    ]));

    expect(DB::table('attachments')->count())->toBe(2);
});

/*
 * size > 0, and the kind vocabulary
 *
 * `size` is what the eviction sweep sums. A zero-size row is a file the budget believes is
 * free while it occupies an inode, and enough of them make the sweep unable to reach the low
 * water at all -- it would evict everything and still measure over budget.
 */

it('refuses a zero-length attachment', function () {
    $uploader = User::factory()->create();

    expect(fn () => insertAttachmentRow(attachmentRow((int) $uploader->id, [
        'size' => 0,
    ])))->toThrow(QueryException::class, 'attachments_size_check');
});

it('refuses a kind outside the four this product stores', function () {
    $uploader = User::factory()->create();

    expect(fn () => insertAttachmentRow(attachmentRow((int) $uploader->id, [
        'kind' => 'archive',
    ])))->toThrow(QueryException::class, 'attachments_kind_check');
});

/*
 * attachments_upload_key_unique -- the enforcement, not the probe
 *
 * The upload path probes for an existing (uploader, upload_key) before it processes bytes, but
 * two devices of one user retrying simultaneously both pass that probe. This index is what
 * makes exactly one of them win -- the difference between one file on disk and two, charged
 * against a budget that evicts other people's photographs to make room.
 */

it('refuses a second attachment under one uploader and upload key', function () {
    $uploader = User::factory()->create();
    $key = (string) Str::uuid();

    insertAttachmentRow(attachmentRow((int) $uploader->id, ['upload_key' => $key]));

    expect(fn () => insertAttachmentRow(attachmentRow((int) $uploader->id, ['upload_key' => $key])))
        ->toThrow(QueryException::class, 'attachments_upload_key_unique');

    expect(DB::table('attachments')->count())->toBe(1);
});

it('lets two uploaders choose the same upload key', function () {
    $ravi = User::factory()->create();
    $asha = User::factory()->create();
    $key = (string) Str::uuid();

    // Scoped to the uploader for the same reason messages_sender_client_unique is scoped to
    // sender_id: one user's choice of UUID must never be able to deny another user an upload.
    insertAttachmentRow(attachmentRow((int) $ravi->id, ['upload_key' => $key]));
    insertAttachmentRow(attachmentRow((int) $asha->id, ['upload_key' => $key]));

    expect(DB::table('attachments')->where('upload_key', $key)->count())->toBe(2);
});

/* The filename column's shape, and the column that must not exist */

it('carries a nullable filename bounded to the configured maximum', function () {
    $filename = collect(DB::select(
        'SELECT data_type, character_maximum_length, is_nullable
           FROM information_schema.columns
          WHERE table_name = ? AND column_name = ?',
        ['attachments', 'filename'],
    ))->first();

    expect($filename)->not->toBeNull();

    // NULLABLE, and null is ORDINARY: every attachment predating the column has none, a voice
    // note has none, and a picture from the photo picker has none.
    expect($filename->is_nullable)->toBe('YES');

    // The width IS the validator's bound. A validator admitting more than the column stores
    // turns a 422 into a 500 at INSERT, which is why the two are pinned together here rather
    // than merely kept consistent by eye -- the same pairing `blurhash varchar(64)` has with
    // `media.blurhash_max`.
    expect($filename->data_type)->toBe('character varying');
    expect((int) $filename->character_maximum_length)
        ->toBe((int) config('skein.media.filename_max'));
});

it('has no updated_at column', function () {
    $columns = collect(DB::select(
        'SELECT column_name FROM information_schema.columns WHERE table_name = ?',
        ['attachments'],
    ))->pluck('column_name');

    // Every mutation of an attachment row is terminal -- bind once, evict once. A second
    // timestamp nothing reads is a column something will trust.
    expect($columns)->not->toContain('updated_at');
});

/* The factory cannot express what the table rejects */

it('produces a valid row from every factory state', function () {
    $uploader = User::factory()->create();

    Attachment::factory()->for($uploader, 'uploader')->image()->create();
    Attachment::factory()->for($uploader, 'uploader')->video()->create();
    Attachment::factory()->for($uploader, 'uploader')->voice()->create();
    Attachment::factory()->for($uploader, 'uploader')->document()->create();
    Attachment::factory()->for($uploader, 'uploader')->unbound()->create();

    expect(DB::table('attachments')->count())->toBe(5);
    expect(DB::table('attachments')->whereNotNull('message_id')->count())
        ->toBe(0, 'an upload produces an UNBOUND attachment; the send is what binds it');
});

it('writes both eviction columns together or not at all', function () {
    $attachment = Attachment::factory()->evicted()->create();

    expect($attachment->storage_key)->toBeNull();
    expect($attachment->evicted_at)->not->toBeNull();
    expect($attachment->isEvicted())->toBeTrue();
    expect($attachment->fresh()->thumb_key)->not->toBeNull();
});

it('keeps the storage keys out of every array and JSON cast', function () {
    $attachment = Attachment::factory()->create();

    // A row like this reaches a log line or an exception context far more often than anyone
    // intends, and the storage key is the one field that names where a user's photograph
    // physically lives.
    expect($attachment->toArray())->not->toHaveKey('storage_key');
    expect($attachment->toArray())->not->toHaveKey('thumb_key');
    expect(json_encode($attachment, JSON_THROW_ON_ERROR))->not->toContain($attachment->getRawOriginal('storage_key'));

    // And the two that stay: they are what a "why is this bubble blank" triage line needs, and
    // neither is user-authored text.
    expect($attachment->toArray())->toHaveKey('mime');
    expect($attachment->toArray())->toHaveKey('blurhash');
});
