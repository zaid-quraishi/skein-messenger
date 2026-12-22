<?php

declare(strict_types=1);

use App\Jobs\FanOutMessage;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Illuminate\Testing\PendingCommand;
use Illuminate\Testing\TestResponse;

function stkFixtureManifestPath(): string
{
    return base_path('tests/Fixtures/stickers/manifest.json');
}

function stkSeed(?string $manifestPath = null): PendingCommand
{
    $args = $manifestPath === null ? [] : ['--manifest' => $manifestPath];

    return test()->artisan('skein:seed-stickers', $args);
}

/**
 * A scratch copy of the fixture manifest (optionally mutated by the caller) plus every file it
 * references, in a fresh temp directory -- so a refusal test can corrupt a hash, drop a
 * licence field, or add a sticker without touching the committed fixture other tests in the
 * same run still read.
 *
 * @param  (callable(array): array)|null  $mutate
 */
function stkScratchManifest(?callable $mutate = null): string
{
    $fixtureDir = dirname(stkFixtureManifestPath());
    $scratchDir = sys_get_temp_dir().'/skein-sticker-fixture-'.Str::uuid();
    mkdir($scratchDir, recursive: true);

    $manifest = json_decode((string) file_get_contents(stkFixtureManifestPath()), true, flags: JSON_THROW_ON_ERROR);

    foreach ($manifest['packs'] as $pack) {
        foreach ($pack['stickers'] as $sticker) {
            foreach (['file', 'thumb'] as $field) {
                $rel = $sticker[$field];
                $dest = $scratchDir.'/'.$rel;
                @mkdir(dirname($dest), recursive: true);
                copy($fixtureDir.'/'.$rel, $dest);
            }
        }
    }

    if ($mutate !== null) {
        $manifest = $mutate($manifest);
    }

    file_put_contents($scratchDir.'/manifest.json', json_encode($manifest, JSON_PRETTY_PRINT));

    return $scratchDir.'/manifest.json';
}

/**
 * Writes one extra file into a scratch manifest's directory (for the "sticker added" case).
 */
function stkScratchWrite(string $manifestPath, string $relative, string $bytes): void
{
    $dest = dirname($manifestPath).'/'.$relative;
    @mkdir(dirname($dest), recursive: true);
    file_put_contents($dest, $bytes);
}

function stkInsertOldPack(string $key, string $title, int $position, int $count = 2): array
{
    $disk = Storage::disk((string) config('skein.media.disk'));
    $packId = DB::table('sticker_packs')->insertGetId([
        'key' => $key,
        'title' => $title,
        'position' => $position,
        'listed' => true,
    ]);

    $ids = [];

    for ($i = 0; $i < $count; $i++) {
        $storageKey = "stickers/{$key}-{$i}.png";
        $disk->put($storageKey, stkTinyPng());
        $ids[] = DB::table('stickers')->insertGetId([
            'pack_id' => $packId,
            'position' => $i,
            'storage_key' => $storageKey,
            'width' => 512,
            'height' => 512,
        ]);
    }

    return ['pack_id' => $packId, 'sticker_ids' => $ids];
}

function stkTinyPng(): string
{
    // 1x1 transparent PNG -- real bytes, `image/png` by finfo, tiny.
    return base64_decode('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=');
}

function stkSend(string $token, int $cid, mixed $sticker, ?string $body = null): TestResponse
{
    $d = ['type' => 'sticker', 'sticker' => $sticker];

    if ($body !== null) {
        $d['body'] = $body;
    }

    return test()->withToken($token)->postJson("/api/v1/conversations/{$cid}/messages", [
        'v' => 1,
        't' => 'msg.send',
        'client_id' => (string) Str::uuid(),
        'cid' => (string) $cid,
        'd' => $d,
    ]);
}

function stkWire(string $token, int $cid, int $messageId): ?array
{
    $response = test()->withToken($token)->postJson('/api/v1/sync', [
        'cursors' => [['cid' => (string) $cid, 'since_rev' => 0]],
    ]);

    foreach ($response->json('d.batches') ?? [] as $batch) {
        foreach ($batch['messages'] ?? [] as $message) {
            if ((int) $message['id'] === $messageId) {
                return $message;
            }
        }
    }

    return null;
}

function stkMsgNew(int $messageId, int $cid): array
{
    $recorder = recordBroadcasts();

    (new FanOutMessage($messageId, $cid))->handle();

    $frame = collect($recorder->sent)->firstWhere('event', 'msg.new');

    expect($frame)->not->toBeNull('no msg.new frame was broadcast, so this asserted nothing');

    return $frame['payload']['d'];
}

beforeEach(function (): void {
    Storage::fake('local');
});

it('seeds the real committed manifest: noto then fluent3d, 48 and 32 stickers, with credit fields', function () {
    stkSeed()->assertSuccessful();

    ['ravi' => $ravi] = pair();
    $packs = test()->withToken($ravi)->getJson('/api/v1/stickers')->assertOk()->json('packs');

    expect(array_map(fn (array $p) => $p['key'], $packs))->toBe(['noto', 'fluent3d'])
        ->and($packs[0]['stickers'])->toHaveCount(48)
        ->and($packs[1]['stickers'])->toHaveCount(32)
        ->and($packs[0]['attribution'])->toContain('Noto Emoji Animation')
        ->and($packs[0]['license_url'])->toBe('https://creativecommons.org/licenses/by/4.0/')
        ->and($packs[0]['license_text'])->toBeNull()
        ->and($packs[1]['attribution'])->toContain('Fluent Emoji 3D')
        ->and($packs[1]['license_text'])->toContain('MIT License');

    foreach ([$packs[0]['stickers'][0], $packs[1]['stickers'][0]] as $sticker) {
        expect($sticker)->toHaveKeys(['id', 'width', 'height', 'emoji', 'animated'])
            ->and($sticker['animated'])->toBeTrue()
            ->and($sticker['emoji'])->not->toBeNull();
    }
});

it('creates both fixture packs, files on disk, in manifest order', function () {
    stkSeed(stkFixtureManifestPath())
        ->assertSuccessful()
        ->expectsOutputToContain('created=2 updated=0 retired=0 skipped=0');

    expect((int) DB::scalar('SELECT count(*) FROM sticker_packs'))->toBe(2)
        ->and((int) DB::scalar('SELECT count(*) FROM stickers'))->toBe(4);

    $disk = Storage::disk((string) config('skein.media.disk'));

    foreach (DB::table('stickers')->get() as $row) {
        expect($disk->exists((string) $row->storage_key))->toBeTrue("{$row->storage_key} must exist")
            ->and($disk->exists((string) $row->thumb_key))->toBeTrue("{$row->thumb_key} must exist");
    }

    stkSeed(stkFixtureManifestPath())
        ->assertSuccessful()
        ->expectsOutputToContain('created=0 updated=0 retired=0 skipped=2');

    expect((int) DB::scalar('SELECT count(*) FROM stickers'))->toBe(4);
});

it('lists only listed packs, retires an old pack without deleting it, and serves every MIME correctly', function () {
    // `media.accel` is on by default (nginx pushes the bytes); there is no nginx here.
    config(['skein.media.accel' => false]);
    $old = stkInsertOldPack('moods', 'Moods', 1);
    stkSeed(stkFixtureManifestPath())->assertSuccessful()
        ->expectsOutputToContain('created=2 updated=0 retired=1 skipped=0');

    ['ravi' => $ravi] = pair();

    $packs = test()->withToken($ravi)->getJson('/api/v1/stickers')->assertOk()->json('packs');
    expect(array_map(fn (array $p) => $p['key'], $packs))->toBe(['fixture-animated', 'fixture-still'])
        ->and((bool) DB::table('sticker_packs')->where('key', 'moods')->value('listed'))->toBeFalse();

    // The old PNG: still renders by id, `image/png`, no thumbnail column, so /thumb falls back
    // to the same file.
    $oldId = $old['sticker_ids'][0];
    $oldFile = test()->withToken($ravi)->get("/api/v1/stickers/{$oldId}/file")->assertOk();
    expect($oldFile->headers->get('Content-Type'))->toBe('image/png');
    $oldThumb = test()->withToken($ravi)->get("/api/v1/stickers/{$oldId}/thumb")->assertOk();
    expect($oldThumb->headers->get('Content-Type'))->toBe('image/png')
        // Both routes stream through PHP here (no X-Accel-Redirect configured in this test),
        // and Symfony's StreamedResponse::getContent() always returns false --
        // ->streamedContent() is what actually captures the bytes (the same helper
        // AttachmentController's own tests use).
        ->and((string) $oldThumb->streamedContent())->toBe((string) $oldFile->streamedContent());

    // A new WebP sticker: correct MIME on both routes, and the thumbnail is NOT the same bytes
    // as the full sticker (it is the small `.t.webp`).
    $webpId = (int) DB::table('stickers')
        ->join('sticker_packs', 'sticker_packs.id', '=', 'stickers.pack_id')
        ->where('sticker_packs.key', 'fixture-animated')
        ->value('stickers.id');
    $webpFile = test()->withToken($ravi)->get("/api/v1/stickers/{$webpId}/file")->assertOk();
    $webpThumb = test()->withToken($ravi)->get("/api/v1/stickers/{$webpId}/thumb")->assertOk();
    expect($webpFile->headers->get('Content-Type'))->toBe('image/webp')
        ->and($webpThumb->headers->get('Content-Type'))->toBe('image/webp')
        // ->getContent() is always false on a StreamedResponse (Symfony); see the note above
        // the old-PNG comparison.
        ->and((string) $webpThumb->streamedContent())->not->toBe((string) $webpFile->streamedContent());

    // A still fixture (PNG-format manifest pack) also round-trips its real MIME.
    $stillId = (int) DB::table('stickers')
        ->join('sticker_packs', 'sticker_packs.id', '=', 'stickers.pack_id')
        ->where('sticker_packs.key', 'fixture-still')
        ->value('stickers.id');
    expect(test()->withToken($ravi)->get("/api/v1/stickers/{$stillId}/file")->assertOk()->headers->get('Content-Type'))
        ->toBe('image/png');

    test()->withToken($ravi)->get('/api/v1/stickers/999999/file')->assertNotFound();
});

it('hands file and thumb to nginx via X-Accel-Redirect under /__media/stickers/, with an empty body', function () {
    stkSeed(stkFixtureManifestPath())->assertSuccessful();
    ['ravi' => $ravi] = pair();

    config(['skein.media.accel' => true]);

    $row = DB::table('stickers')->first();

    $file = test()->withToken($ravi)->get("/api/v1/stickers/{$row->id}/file")->assertOk();
    expect($file->headers->get('X-Accel-Redirect'))->toBe('/__media/'.$row->storage_key)
        ->and($file->getContent())->toBe('');

    $thumb = test()->withToken($ravi)->get("/api/v1/stickers/{$row->id}/thumb")->assertOk();
    expect($thumb->headers->get('X-Accel-Redirect'))->toBe('/__media/'.$row->thumb_key)
        ->and($thumb->getContent())->toBe('');
});

it('carries animated and emoji on the sticker object: send ack, msg.new, and a full sync read', function () {
    stkSeed(stkFixtureManifestPath())->assertSuccessful();
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $sticker = DB::table('stickers')->where('emoji', "\u{1F600}")->first();
    expect($sticker)->not->toBeNull();

    $ack = stkSend($ravi, $cid, ['id' => $sticker->id])->assertCreated();
    expect($ack->json('d.message_id'))->not->toBeNull();
    $id = (int) $ack->json('d.message_id');

    // Note: on THIS ack the sticker sub-object is not itself echoed (the ack names the
    // message, not a rendered copy) -- msg.new, sync and a direct read are where the
    // reader-facing row is checked; see below.
    $msgNew = stkMsgNew($id, $cid);
    expect($msgNew['sticker']['animated'])->toBeTrue()
        ->and($msgNew['sticker']['emoji'])->toBe("\u{1F600}");

    $synced = stkWire($asha, $cid, $id);
    expect($synced)->not->toBeNull()
        ->and($synced['sticker']['animated'])->toBeTrue()
        ->and($synced['sticker']['emoji'])->toBe("\u{1F600}");
});

it('still renders and forwards an old sticker message untouched by the new seeder', function () {
    $old = stkInsertOldPack('blobs', 'Blobs', 1);
    stkSeed(stkFixtureManifestPath())->assertSuccessful();

    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();
    $oldId = $old['sticker_ids'][0];

    $id = (int) stkSend($ravi, $cid, ['id' => $oldId])->assertCreated()->json('d.message_id');
    $synced = stkWire($asha, $cid, $id);
    expect($synced['sticker']['id'])->toBe((string) $oldId)
        // The old rows carry no emoji/animated: false/null, never omitted -- exactly what a
        // reader with no catalog entry for a RETIRED pack needs riding on the row.
        ->and($synced['sticker']['animated'])->toBeFalse()
        ->and($synced['sticker']['emoji'])->toBeNull();

    // "Forwarding" a sticker is sending the same id again -- there is no separate forward
    // endpoint for any message type in this product (routes/api.php).
    stkSend($ravi, $cid, ['id' => $oldId])->assertCreated();
    expect((int) DB::scalar('SELECT count(*) FROM message_stickers WHERE sticker_id = ?', [$oldId]))->toBe(2);
});

it('refuses a tampered file, naming the sticker, and writes nothing to the database or disk', function () {
    $slug = json_decode((string) file_get_contents(stkFixtureManifestPath()), true)['packs'][0]['stickers'][0]['slug'];

    $manifest = stkScratchManifest(function (array $m): array {
        $m['packs'][0]['stickers'][0]['sha256'] = str_repeat('0', 64);

        return $m;
    });

    stkSeed($manifest)->assertFailed()->expectsOutputToContain($slug);

    expect((int) DB::scalar('SELECT count(*) FROM sticker_packs'))->toBe(0)
        ->and(Storage::disk((string) config('skein.media.disk'))->allFiles('stickers'))->toBeEmpty();
});

it('refuses a pack with no licence link, and writes nothing', function () {
    $manifest = stkScratchManifest(function (array $m): array {
        $m['packs'][0]['license_url'] = '';

        return $m;
    });

    stkSeed($manifest)->assertFailed()->expectsOutputToContain('fixture-animated');

    expect((int) DB::scalar('SELECT count(*) FROM sticker_packs'))->toBe(0);
});

it('refuses a manifest that adds a sticker to an already-seeded pack, naming the pack, and writes nothing new', function () {
    stkSeed(stkFixtureManifestPath())->assertSuccessful();
    $before = (int) DB::scalar('SELECT count(*) FROM stickers');

    $fixture = json_decode((string) file_get_contents(stkFixtureManifestPath()), true, flags: JSON_THROW_ON_ERROR);
    $sourceSticker = $fixture['packs'][0]['stickers'][0];

    $manifest = stkScratchManifest(function (array $m) use ($sourceSticker): array {
        $extra = $sourceSticker;
        $extra['slug'] = 'extra-added-sticker';
        $extra['file'] = 'animated/extra-added-sticker.webp';
        $extra['thumb'] = 'animated/extra-added-sticker.t.webp';
        $m['packs'][0]['stickers'][] = $extra;

        return $m;
    });

    $fixtureDir = dirname(stkFixtureManifestPath());
    $bytes = file_get_contents($fixtureDir.'/'.$sourceSticker['file']);
    $thumbBytes = file_get_contents($fixtureDir.'/'.$sourceSticker['thumb']);
    stkScratchWrite($manifest, 'animated/extra-added-sticker.webp', $bytes);
    stkScratchWrite($manifest, 'animated/extra-added-sticker.t.webp', $thumbBytes);

    stkSeed($manifest)->assertFailed()->expectsOutputToContain('fixture-animated');

    expect((int) DB::scalar('SELECT count(*) FROM stickers'))->toBe($before);
});

it('refuses a manifest that changes an already-seeded sticker\'s emoji, naming the pack', function () {
    stkSeed(stkFixtureManifestPath())->assertSuccessful();

    $manifest = stkScratchManifest(function (array $m): array {
        $m['packs'][0]['stickers'][0]['emoji'] = '🎉';

        return $m;
    });

    stkSeed($manifest)->assertFailed()->expectsOutputToContain('fixture-animated');

    expect((string) DB::table('stickers')
        ->where('storage_key', 'stickers/animated/fixture-grin.webp')
        ->value('emoji'))->toBe('😀');
});

it('refuses a manifest that changes an already-seeded sticker\'s thumbnail bytes, naming the pack', function () {
    stkSeed(stkFixtureManifestPath())->assertSuccessful();

    // A different, but still validly-imaged, thumbnail: proves the check catches the
    // THUMBNAIL's own hash independently of the main file's -- the main file's sha256 is
    // untouched and would validate fine on its own.
    $newThumbBytes = stkTinyPng();
    $newThumbHash = hash('sha256', $newThumbBytes);

    $manifest = stkScratchManifest(function (array $m) use ($newThumbHash): array {
        $m['packs'][0]['stickers'][0]['thumb_sha256'] = $newThumbHash;

        return $m;
    });

    // stkScratchManifest already copied the fixture's original thumb bytes into the scratch
    // dir; overwrite them with the new bytes so the FILE's actual hash matches what the
    // manifest now declares -- otherwise validateManifest's own file-vs-manifest hash check
    // would refuse first, for a different reason than the one under test here.
    file_put_contents(dirname($manifest).'/animated/fixture-grin.t.webp', $newThumbBytes);

    stkSeed($manifest)->assertFailed()->expectsOutputToContain('fixture-animated');
});
