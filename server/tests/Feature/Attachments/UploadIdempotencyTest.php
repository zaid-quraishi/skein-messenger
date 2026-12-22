<?php

declare(strict_types=1);

use App\Models\Attachment;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Tests\Feature\Attachments\MediaFixtures as Fx;

/*
 * Idempotency under a client-minted upload key
 *
 * `SendMessageTest`'s dedupe test with a larger bill attached. A send retried after a lost
 * response costs a duplicate row; an UPLOAD retried after one costs a duplicate FILE, charged
 * against a fixed 30 GB budget that evicts other people's photographs to make room for it.
 *
 * The probe is an optimisation.
 */

beforeEach(function (): void {
    Storage::fake('local');
});

it('returns the original attachment, byte-identically, when an upload is replayed', function () {
    ['token' => $token] = signIn();

    $meta = Fx::meta('image');

    $first = Fx::post($token, $meta, Fx::upload(Fx::jpeg(200, 150), 'p.jpg'), Fx::thumb())
        ->assertCreated();

    $stored = Fx::storedFiles();
    $fingerprint = array_map(fn (string $key) => md5(Fx::disk()->get($key)), $stored);

    // The identical request again -- the same key, the same bytes.
    $replay = Fx::post($token, $meta, Fx::upload(Fx::jpeg(200, 150), 'p.jpg'), Fx::thumb())
        ->assertOk();

    // `201` then `200`, with a body that is identical down to the byte: the send path's
    // contract exactly, so a client that ignores the status is still correct and the status is
    // a free metrics signal.
    expect($replay->json('attachment'))->toBe($first->json('attachment'));

    expect(Attachment::count())->toBe(1);

    // One original and one thumbnail, unchanged. Nothing was re-encoded and no second
    // thumbnail was written -- the replay never reached a decoder.
    expect(Fx::storedFiles())->toBe($stored);
    expect(array_map(fn (string $key) => md5(Fx::disk()->get($key)), Fx::storedFiles()))->toBe($fingerprint);

    // The budget counted the file once.
    $budget = (int) DB::scalar('SELECT COALESCE(SUM(size), 0) FROM attachments WHERE storage_key IS NOT NULL');
    expect($budget)->toBe((int) Attachment::query()->firstOrFail()->size);
});

it('lets the unique index, not the probe, decide a race on one key', function () {
    ['token' => $token, 'user' => $user] = signIn();

    $meta = Fx::meta('image');
    $winnerId = null;

    /*
     * The other device commits between this request's probe and its INSERT.
     *
     * A query listener rather than a model event, and that matters: the INSERT runs inside a
     * savepoint that the 23505 rolls back, so a competing row written from
     * `Attachment::creating` would be rolled back WITH it and the recovery would have nothing
     * to find. Committing it the moment the probe's SELECT returns puts it outside that
     * savepoint, which is where the real winner -- on its own connection -- is.
     */
    DB::listen(function ($query) use (&$winnerId, $meta, $user): void {
        if ($winnerId !== null || ! str_contains($query->sql, 'from "attachments"')) {
            return;
        }

        $key = 'att/ff/'.Str::uuid();

        Fx::disk()->put($key, 'the winner original');
        Fx::disk()->put($key.'.t', 'the winner thumbnail');

        $winnerId = DB::table('attachments')->insertGetId([
            'uploader_id' => $user->id,
            'upload_key' => $meta['upload_key'],
            'kind' => 'image',
            'storage_key' => $key,
            'thumb_key' => $key.'.t',
            'mime' => 'image/jpeg',
            'size' => 4471,
            'width' => 200,
            'height' => 150,
            'blurhash' => Fx::BLURHASH,
        ], 'id');
    });

    $response = Fx::post($token, $meta, Fx::upload(Fx::jpeg(200, 150), 'p.jpg'), Fx::thumb())
        ->assertOk();

    // Neither caller fails, and both hold the same attachment id.
    expect($response->json('attachment.id'))->toBe($winnerId);
    expect(Attachment::count())->toBe(1);

    // Exactly one original and one thumbnail afterwards: the loser deleted the two files IT
    // wrote, and the winner's -- under a different random uuid -- are untouched.
    expect(Fx::storedFiles())->toHaveCount(2);
    expect(Fx::disk()->get(Attachment::query()->firstOrFail()->storage_key))->toBe('the winner original');
});

it('lets two different users choose the same key value', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');

    $key = (string) Str::uuid();

    $first = Fx::post($ravi, Fx::meta('document', ['upload_key' => $key]), Fx::upload(Fx::pdf(), 'a.pdf'))
        ->assertCreated();

    // The index is scoped to the uploader, for the same reason `messages_sender_client_unique`
    // is scoped to the sender.
    $second = Fx::post($asha, Fx::meta('document', ['upload_key' => $key]), Fx::upload(Fx::pdf(), 'a.pdf'))
        ->assertCreated();

    expect($second->json('attachment.id'))->not->toBe($first->json('attachment.id'));
    expect(Attachment::count())->toBe(2);
});

it('does not disturb a binding when the upload behind it is replayed', function () {
    ['ravi' => $token, 'cid' => $cid] = pair();

    $meta = Fx::meta('image');

    $first = Fx::post($token, $meta, Fx::upload(Fx::jpeg(200, 150), 'p.jpg'), Fx::thumb())
        ->assertCreated();

    // A real message, then the binding written directly. Driving the bind through the send
    // path would make this test fail for send reasons; what it is about is that a REPLAY
    // leaves whatever binding it finds alone.
    $messageId = (int) test()->withToken($token)
        ->postJson("/api/v1/conversations/{$cid}/messages", ['client_id' => (string) Str::uuid(), 'body' => 'here'])
        ->assertCreated()
        ->json('d.message_id');

    DB::table('attachments')->where('id', $first->json('attachment.id'))->update(['message_id' => $messageId]);

    $replay = Fx::post($token, $meta, Fx::upload(Fx::jpeg(200, 150), 'p.jpg'), Fx::thumb())->assertOk();

    expect($replay->json('attachment.id'))->toBe($first->json('attachment.id'));

    // Still bound, to the same message. A replay unbinds, rebinds and resurrects nothing; it
    // reports the attachment as it currently stands.
    expect((int) Attachment::query()->firstOrFail()->message_id)->toBe($messageId);
    expect(Attachment::count())->toBe(1);
    expect(DB::table('messages')->count())->toBe(1);
});

it('reports an evicted attachment as still evicted on replay and restores nothing', function () {
    ['token' => $token] = signIn();

    $meta = Fx::meta('image');

    $first = Fx::post($token, $meta, Fx::upload(Fx::jpeg(200, 150), 'p.jpg'), Fx::thumb())
        ->assertCreated();

    $attachment = Attachment::query()->firstOrFail();
    $original = $attachment->storage_key;

    // The eviction sweep, in the one shape the table's CHECK permits: null the key and stamp
    // the time, inseparably, then unlink.
    DB::table('attachments')->where('id', $attachment->id)
        ->update(['storage_key' => null, 'evicted_at' => now()]);
    Fx::disk()->delete($original);

    $replay = Fx::post($token, $meta, Fx::upload(Fx::jpeg(200, 150), 'p.jpg'), Fx::thumb())->assertOk();

    expect($replay->json('attachment.id'))->toBe($first->json('attachment.id'));
    expect($replay->json('attachment.evicted'))->toBeTrue();

    // The original is not restored to disk and no second attachment exists. The thumbnail is
    // untouched, which is why the evicted state renders as a blurred picture rather than a
    // grey hole.
    expect(Fx::disk()->exists($original))->toBeFalse();
    expect(Fx::storedFiles())->toHaveCount(1);
    expect(Attachment::count())->toBe(1);
    expect(Attachment::query()->firstOrFail()->storage_key)->toBeNull();

    // The BlurHash survived eviction too.
    expect($replay->json('attachment.blurhash'))->toBe(Fx::BLURHASH);
});

it('accepts a re-upload under the key of a truncated attempt as a first-time upload', function () {
    ['token' => $token] = signIn();

    $meta = Fx::meta('image');

    // The interrupted attempt: sniffs as a JPEG, does not decode, creates nothing. There is no
    // partial server-side state for the retry to collide with, which is what makes the
    // client's remedy "send the whole file again under the same key".
    Fx::post($token, $meta, Fx::upload(Fx::truncatedJpeg(), 'p.jpg'), Fx::thumb())
        ->assertStatus(422);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);

    Fx::post($token, $meta, Fx::upload(Fx::jpeg(200, 150), 'p.jpg'), Fx::thumb())
        ->assertCreated();

    expect(Attachment::count())->toBe(1);
});

it('discards the bytes of a replay without writing them', function () {
    ['token' => $token] = signIn();

    $meta = Fx::meta('document');

    Fx::post($token, $meta, Fx::upload(Fx::pdf(), 'a.pdf'))->assertCreated();

    // A replay whose bytes are entirely different is still a replay: the key is the sole
    // client-supplied identity of the upload, and the bytes beside it are discarded WITHOUT
    // being written rather than compared.
    $replay = Fx::post($token, $meta, Fx::upload(Fx::zip(), 'a.zip'))->assertOk();

    expect($replay->json('attachment.mime'))->toBe('application/pdf');
    expect(Fx::storedFiles())->toHaveCount(1);
    expect(Fx::disk()->get(Fx::storedFiles()[0]))->toBe(Fx::pdf());
});
