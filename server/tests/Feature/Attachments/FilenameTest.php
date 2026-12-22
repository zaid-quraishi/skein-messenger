<?php

declare(strict_types=1);

use App\Jobs\FanOutMessage;
use App\Models\Attachment;
use App\Support\Text;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Tests\Feature\Attachments\MediaFixtures as Fx;
use Tests\Support\Download;
use Tests\Support\Media;

/*
 * The document filename: recorded, sanitised, and deciding nothing
 *
 * This suite pays for a REVERSAL.
 */

beforeEach(function (): void {
    Storage::fake('local');
});

/**
 * A document uploaded under `$name`, returning its attachment id.
 *
 * The name travels in the `meta` part and NOT as the multipart file's own name, which is what
 * the client actually does: `MediaEncoder.stageDocument()` reads
 * `OpenableColumns.DISPLAY_NAME` and puts it on the descriptor. The second argument here is
 * left a constant blob name precisely so that a test cannot accidentally pass by reading the
 * part name instead.
 */
function filenameUpload(string $token, mixed $name, ?string $bytes = null): int
{
    return (int) Fx::post($token, Fx::meta('document', ['filename' => $name]), Fx::upload($bytes ?? Fx::pdf(), 'blob'))
        ->assertCreated()
        ->json('attachment.id');
}

/** The stored value, read from the table rather than from any presenter. */
function filenameStored(int $attachmentId): ?string
{
    return Attachment::query()->findOrFail($attachmentId)->filename;
}

/**
 * The `msg.new` payload for one message, captured off the broadcaster.
 *
 * Named for this file rather than shared: a `function` declared in a Pest file is visible to
 * every file in the same process, which under `--parallel` is an arbitrary subset -- so two
 * files declaring `msgNewFor()` is a fatal redeclaration nobody can reproduce serially.
 *
 * @return array<string, mixed>
 */
function filenameMsgNew(int $messageId, int $cid): array
{
    $recorder = recordBroadcasts();

    (new FanOutMessage($messageId, $cid))->handle();

    $frame = collect($recorder->sent)->firstWhere('event', 'msg.new');

    expect($frame)->not->toBeNull('no msg.new frame was broadcast, so this asserted nothing');

    return $frame['payload']['d'];
}

/**
 * One row out of a `/sync` batch, by client_id.
 *
 * @return array<string, mixed>
 */
function filenameSyncRow(string $token, int $cid, string $clientId): array
{
    $row = collect(batchFor(sync($token, [$cid => 0]), $cid)['messages'])
        ->firstWhere('client_id', $clientId);

    expect($row)->not->toBeNull('the message was not in the sync batch, so this asserted nothing');

    return $row;
}

/* One value, four paths, byte for byte */

it('records the sanitised name and returns it byte-identically on all four serialisation paths', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $name = 'Quarterly Report 2026.pdf';
    $term = 'zqw'.Str::lower(Str::random(12));

    $id = filenameUpload($ravi, $name);

    expect(filenameStored($id))->toBe($name);

    $clientId = (string) Str::uuid();

    $ack = Media::send($ravi, $cid, $id, 'media', ['body' => "the deck {$term}"], $clientId)
        ->assertStatus(201);

    $messageId = (int) $ack->json('d.message_id');

    // 4. A history read is `GET /search` on this product -- the only route that returns a
    //    message the caller did not just send or sync.
    $results = collect(searchApi($ravi, $term)->assertOk()->json('results'))
        ->firstWhere('message.id', $messageId);

    expect($results)->not->toBeNull('the message was not in the search results, so this asserted nothing');

    $paths = [
        'ack' => $ack->json('d.attachment'),
        'msg.new' => filenameMsgNew($messageId, $cid)['attachment'],
        'sync batch' => filenameSyncRow($ravi, $cid, $clientId)['attachment'],
        'history read' => $results['message']['attachment'],
    ];

    foreach ($paths as $path => $object) {
        expect($object['filename'])->toBe($name, "the {$path} path did not carry the name");
    }

    // Byte-identical and not merely equivalent: encoded, so key ORDER counts. A wire field
    // carried by one path and not another surfaces on this system as a conversation that
    // silently stops synchronising, never as an error.
    $encoded = array_map(fn (array $o): string => json_encode($o, JSON_THROW_ON_ERROR), $paths);

    expect(array_unique($encoded))->toHaveCount(1, 'the four paths disagreed: '.implode(' | ', $encoded));
});

it('carries filename as a present null on an attachment that records none', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    // The ordinary case, not a defect: every attachment created before names were recorded,
    // every voice note, and every image from a photo picker.
    $id = (int) Fx::post($ravi, Fx::meta('document'), Fx::upload(Fx::pdf(), 'blob'))
        ->assertCreated()
        ->json('attachment.id');

    $clientId = (string) Str::uuid();
    $ack = Media::send($ravi, $cid, $id, 'media', [], $clientId)->assertStatus(201);

    $row = filenameSyncRow($ravi, $cid, $clientId)['attachment'];

    // PRESENT and null, never omitted -- so a client's decoder sees one shape and branches on
    // a value rather than on the existence of a key.
    expect($row)->toHaveKey('filename')
        ->and($row['filename'])->toBeNull()
        ->and($ack->json('d.attachment'))->toHaveKey('filename')
        ->and($ack->json('d.attachment.filename'))->toBeNull();
});

/* The sanitiser, against its two threats */

it('strips a bidirectional override so the stored name renders with its true extension', function () {
    ['token' => $token] = signIn();

    // The attack, exactly: U+202E before a reversed extension makes this render as
    // `photo_exe.png` in every bidi-correct renderer -- which is every renderer this product
    // has and every one the web client will have.
    $id = filenameUpload($token, "photo_\u{202E}gnp.exe");

    $stored = (string) filenameStored($id);

    expect($stored)->toBe('photo_gnp.exe');

    // The property, stated as a property rather than as this one literal: no character that
    // can reorder a rendering survives, so the extension a reader SEES is the extension the
    // value ENDS with.
    expect(preg_match(Text::FORBIDDEN, $stored))->toBe(0);
    expect(pathinfo($stored, PATHINFO_EXTENSION))->toBe('exe');

    // And the whole family, not just the one character the example uses.
    foreach (["a\u{202A}b.txt", "a\u{202B}b.txt", "a\u{202D}b.txt", "a\u{2066}b.txt", "a\u{2069}b.txt"] as $hostile) {
        expect(filenameStored(filenameUpload($token, $hostile)))->toBe('ab.txt');
    }
});

it('reduces a path to a bare name and stores a bare traversal token as absent', function () {
    ['token' => $token] = signIn();

    $cases = [
        '../../etc/passwd' => 'passwd',
        'C:\\Users\\someone\\report.docx' => 'report.docx',
        '..' => null,
        '.' => null,
        // Both separator families on every platform: `basename()` treats `\` as one only on
        // Windows, which is why it is not what does this work.
        '/var/tmp/notes.txt' => 'notes.txt',
        // Stripping can CREATE a traversal token, so the refusal is evaluated after the strip
        // rather than before it.
        ".\u{200B}." => null,
    ];

    foreach ($cases as $sent => $expected) {
        $id = filenameUpload($token, $sent);
        $stored = filenameStored($id);

        expect($stored)->toBe($expected, "«{$sent}» stored as ".var_export($stored, true));

        if ($stored !== null) {
            expect($stored)->not->toContain('/')->and($stored)->not->toContain('\\');
        }

        // The location was minted here and from nothing the client sent: a fresh UUID under a
        // two-character shard, so a filename column can never become "store it under its own
        // name".
        $key = (string) Attachment::query()->findOrFail($id)->storage_key;

        expect($key)->toMatch('#^att/[0-9a-f]{2}/[0-9a-f-]{36}$#');
    }
});

it('strips a carriage return and a line feed, and the download response is not split', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = filenameUpload($ravi, "note\r\nX-Injected: yes\r\n\r\nbody.pdf");

    $stored = (string) filenameStored($id);

    expect($stored)->toBe('noteX-Injected: yesbody.pdf')
        ->and($stored)->not->toContain("\r")
        ->and($stored)->not->toContain("\n");

    Media::send($ravi, $cid, $id)->assertStatus(201);

    $response = Download::original($asha, $id)->assertOk();

    // The header the injection aimed at does not exist, and the one it rode on is a single
    // well-formed line. The percent-encoding on top is an ENCODING and not the defence -- the
    // defence stripped the bytes before storage.
    expect($response->headers->has('X-Injected'))->toBeFalse();

    $disposition = (string) $response->headers->get('Content-Disposition');

    expect($disposition)->not->toContain("\r")
        ->and($disposition)->not->toContain("\n")
        ->and($disposition)->toStartWith("attachment; filename*=UTF-8''")
        ->and(rawurldecode(substr($disposition, strlen("attachment; filename*=UTF-8''"))))->toBe($stored);
});

it('stores no name when every character is strippable, and the upload still succeeds', function () {
    ['token' => $token] = signIn();

    // A name that cannot be represented is a name worth discarding, never an upload worth
    // losing: there is no refusal here and no new `ErrorCode`.
    foreach (["\u{200B}\u{202E}\u{FEFF}", "\r\n\t", '   ', '', "\u{2028}\u{2029}"] as $unusable) {
        $id = filenameUpload($token, $unusable);

        expect(filenameStored($id))->toBeNull();
    }

    // A non-string is discarded on the same terms rather than refused -- a client sending a
    // field it has no way to know is dead must not break.
    expect(filenameStored(filenameUpload($token, 42)))->toBeNull();
    expect(filenameStored(filenameUpload($token, ['name' => 'x.pdf'])))->toBeNull();
    expect(filenameStored(filenameUpload($token, null)))->toBeNull();

    expect(Attachment::whereNotNull('filename')->count())->toBe(0);
});

it('truncates an over-long name from the middle so the extension survives', function () {
    ['token' => $token] = signIn();

    $max = (int) config('skein.media.filename_max');

    $long = str_repeat('a', 300).'.pdf';

    $stored = (string) filenameStored(filenameUpload($token, $long));

    expect(mb_strlen($stored, 'UTF-8'))->toBe($max)
        // The extension is the whole reason the cut is in the middle: a truncation that ate it
        // would turn a label into a lie of another kind.
        ->and($stored)->toEndWith('.pdf')
        ->and($stored)->toStartWith(str_repeat('a', 10));

    // The bound is code points and not bytes, so a multi-byte name is not cut short of what
    // the varchar(255) column would have taken.
    $wide = str_repeat('é', 400).'.txt';

    expect(mb_strlen((string) filenameStored(filenameUpload($token, $wide)), 'UTF-8'))->toBe($max);

    // Exactly at the bound is kept whole.
    $exact = str_repeat('b', $max - 4).'.pdf';

    expect(filenameStored(filenameUpload($token, $exact)))->toBe($exact);
});

/* 2.6 -- the name decides nothing, which is an absence and so is asserted */

it('records a name on PNG bytes that declared themselves a PDF, and lets it decide nothing', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $response = Fx::post(
        $ravi,
        Fx::meta('document', ['blurhash' => Fx::BLURHASH, 'filename' => 'invoice.pdf']),
        Fx::upload(Fx::png(64, 48), 'invoice.pdf', 'application/pdf'),
        Fx::thumb(),
    )->assertCreated();

    // The declared kind said `document`, the declared media type said PDF and the name says
    // `.pdf`. All three influenced nothing: the bytes are a PNG.
    expect($response->json('attachment.kind'))->toBe('image')
        ->and($response->json('attachment.mime'))->toBe('image/png')
        // ...and the name is kept, as a LABEL beside the sniffed type, so a name that
        // disagrees with the bytes is VISIBLE rather than concealed.
        ->and($response->json('attachment.filename'))->toBe('invoice.pdf');

    $id = (int) $response->json('attachment.id');
    $attachment = Attachment::query()->findOrFail($id);

    // The storage key contains no part of the name.
    $key = (string) $attachment->storage_key;

    expect($key)->toMatch('#^att/[0-9a-f]{2}/[0-9a-f-]{36}$#')
        ->and($key)->not->toContain('invoice')
        ->and($key)->not->toContain('pdf')
        ->and((string) $attachment->thumb_key)->toBe($key.'.t');

    Media::send($ravi, $cid, $id)->assertStatus(201);

    // The served `Content-Type` is the `mime` COLUMN and never anything derived from the
    // extension, and the disposition is the derived kind's.
    $download = Download::original($asha, $id)->assertOk();

    expect($download->headers->get('Content-Type'))->toBe('image/png')
        ->and($download->headers->get('Content-Disposition'))->toStartWith('inline;');
});

it('applies the cap of the derived kind and never one the name suggests', function () {
    ['token' => $token] = signIn();

    // 12 MB of PNG named `report.pdf` and declared `document`. A document's cap is 25 MB and
    // an image's is 10 MB; the refusal names `image`, so the cap was keyed on the bytes and
    // not on the name or the declaration.
    Fx::post(
        $token,
        Fx::meta('document', ['blurhash' => Fx::BLURHASH, 'filename' => 'report.pdf']),
        Fx::uploadOfSize(Fx::png(600, 400), 12 * 1024 * 1024, 'blob'),
        Fx::thumb(),
    )
        ->assertStatus(413)
        ->assertJsonPath('error.code', 'attachment_too_large')
        ->assertJsonPath('error.fields.kind', 'image')
        ->assertJsonPath('error.fields.cap_bytes', 10_000_000);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('accepts an executable, a shell script and an archive as documents, because no allowlist may read a name', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $cases = [
        ['payload.exe', Fx::elf()],
        ['script.sh', "#!/bin/sh\necho hello\n"],
        ['archive.zip', Fx::zip()],
    ];

    foreach ($cases as [$name, $bytes]) {
        $id = filenameUpload($ravi, $name, $bytes);

        $attachment = Attachment::query()->findOrFail($id);

        expect($attachment->kind)->toBe('document', "«{$name}» was not accepted as a document")
            ->and($attachment->filename)->toBe($name);

        Media::send($ravi, $cid, $id)->assertStatus(201);

        expect(Download::original($asha, $id)->assertOk()->headers->get('Content-Disposition'))
            ->toStartWith('attachment;');
    }
});
