<?php

declare(strict_types=1);

use App\Models\Attachment;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Tests\Feature\Attachments\MediaFixtures as Fx;

/*
 * The upload validation pipeline
 *
 * The server decides what was uploaded; the client's declaration decides nothing except whether
 * an AUDIO original is a voice note or a document -- the one distinction no inspection of the
 * bytes can make.
 *
 * Every fixture here is real bytes. A `fake()` blob with a `.jpg` on the end would exercise the
 * client declaration, which is the single input this pipeline is built to ignore.
 */

beforeEach(function (): void {
    Storage::fake('local');
});

it('refuses an executable declared as a JPEG at the sniff, before any decoder runs', function () {
    ['token' => $token] = signIn();

    // A client that believes it holds a JPEG sends a thumbnail and a BlurHash with it. The
    // bytes sniff as an unidentifiable binary, so the DERIVED kind is `document` -- and a
    // document supplying either is refused. The decoder is never reached, which is the
    // property: GD is handed nothing.
    Fx::post($token, Fx::meta('image'), Fx::upload(Fx::elf(), 'photo.jpg', 'image/jpeg'), Fx::thumb())
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.thumb', ['not_permitted']);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('refuses a sixty-megapixel JPEG on its header, before GD allocates', function () {
    ['token' => $token] = signIn();

    // 10000 x 6000. GD would decompress that to width x height x 4 = 240 MB regardless of the
    // file's size, and die as a FATAL error rather than an exception. `getimagesize()` reads
    // the SOF0 marker and refuses first.
    Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::jpegClaiming(10_000, 6_000), 'huge.jpg', 'image/jpeg'),
        Fx::thumb(),
    )
        ->assertStatus(422)
        ->assertJsonPath('error.fields.file', ['too_many_pixels']);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('stores a PNG that declared itself a PDF as a PNG image', function () {
    ['token' => $token] = signIn();

    $response = Fx::post(
        $token,
        Fx::meta('document'),
        Fx::upload(Fx::png(64, 48), 'invoice.pdf', 'application/pdf'),
    );

    // The declared kind said `document`, the declared media type said PDF and the filename
    // said `.pdf`. All three influenced nothing: the bytes are a PNG, so the attachment is an
    // image -- and being an image is what makes the metadata strip unavoidable, which is why
    // mis-declaring the kind must not be a way around it.
    $response->assertStatus(422)->assertJsonPath('error.fields.thumb', ['required']);

    // With the thumbnail and BlurHash an image genuinely needs, it is accepted as one.
    $accepted = Fx::post(
        $token,
        Fx::meta('document', ['blurhash' => Fx::BLURHASH]),
        Fx::upload(Fx::png(64, 48), 'invoice.pdf', 'application/pdf'),
        Fx::thumb(),
    )->assertCreated();

    expect($accepted->json('attachment.kind'))->toBe('image');
    expect($accepted->json('attachment.mime'))->toBe('image/png');
    expect($accepted->json('attachment.width'))->toBe(64);
});

it('treats an animated GIF as an image, carrying the animated flag, and keeps every frame byte for byte', function () {
    ['token' => $token] = signIn();

    $gif = Fx::animatedGif();

    $response = Fx::post($token, Fx::meta('image'), Fx::upload($gif, 'loop.gif', 'image/gif'), Fx::thumb())
        ->assertCreated();

    expect($response->json('attachment.kind'))->toBe('image');
    expect($response->json('attachment.mime'))->toBe('image/gif');
    expect($response->json('attachment.animated'))->toBeTrue();
    expect($response->json('attachment.borderless'))->toBeFalse();
    expect($response->json('attachment.width'))->toBe(2);
    expect($response->json('attachment.height'))->toBe(2);
    expect($response->json('attachment.blurhash'))->toBe(Fx::BLURHASH);

    // This fixture carries no metadata at all (no comment, no XMP/ICC application extension,
    // no trailing bytes, and it already has a trailer), so the container walk keeps every byte
    // it read: the stored original is byte-identical to what was sent, and so is every frame.
    $stored = Attachment::query()->firstOrFail();
    expect(Fx::disk()->get($stored->storage_key))->toBe($gif);
    expect($stored->thumb_key)->not->toBeNull();
});

it('accepts a zip, a pdf, an mp3 and an unidentifiable file as documents with no allowlist', function () {
    ['token' => $token] = signIn();

    $cases = [
        ['zip.zip', Fx::zip(), 'application/zip'],
        ['deck.pdf', Fx::pdf(), 'application/pdf'],
        ['song.mp3', Fx::mp3(), 'audio/mpeg'],
        // Nothing recognised at all still records a type and is still accepted.
        ['thing.bin', Fx::unidentifiable(), 'application/octet-stream'],
    ];

    foreach ($cases as [$name, $bytes, $mime]) {
        $response = Fx::post($token, Fx::meta('document'), Fx::upload($bytes, $name))->assertCreated();

        expect($response->json('attachment.kind'))->toBe('document');
        expect($response->json('attachment.mime'))->toBe($mime);
        expect($response->json('attachment.size'))->toBe(strlen($bytes));
    }

    expect(Attachment::count())->toBe(4);
});

it('refuses a zero-length body permanently and retains nothing', function () {
    ['token' => $token] = signIn();

    Fx::post($token, Fx::meta('document'), Fx::upload('', 'empty.bin'))
        ->assertStatus(422)
        ->assertJsonPath('error.fields.file', ['empty']);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('refuses an upload with no key, an empty key and a malformed key', function () {
    ['token' => $token] = signIn();

    $file = fn () => Fx::upload(Fx::pdf(), 'x.pdf');

    Fx::post($token, ['kind' => 'document'], $file())
        ->assertStatus(422)->assertJsonPath('error.fields.upload_key', ['required']);

    Fx::post($token, ['kind' => 'document', 'upload_key' => ''], $file())
        ->assertStatus(422)->assertJsonPath('error.fields.upload_key', ['required']);

    Fx::post($token, ['kind' => 'document', 'upload_key' => 'not-a-uuid'], $file())
        ->assertStatus(422)->assertJsonPath('error.fields.upload_key', ['invalid']);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('creates an attachment and nothing else', function () {
    // The whole of the "nothing else" property in one test: an upload is storage work. Only
    // the send that follows it is a conversation event.
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $before = DB::table('conversations')->where('id', $cid)->first();

    // Faked here rather than in `beforeEach`, so the signup and conversation creation above
    // still run for real and only the UPLOAD is watched.
    Queue::fake();

    $response = Fx::post($ravi, Fx::meta('image'), Fx::upload(Fx::jpeg(200, 150), 'p.jpg'), Fx::thumb())
        ->assertCreated();

    // No fan-out and no push: an upload wakes no device, because only the send that follows it
    // is a conversation event.
    Queue::assertNothingPushed();

    expect(DB::table('messages')->count())->toBe(0);

    $after = DB::table('conversations')->where('id', $cid)->first();

    expect((int) $after->last_seq)->toBe((int) $before->last_seq);
    expect((int) $after->last_rev)->toBe((int) $before->last_rev);
    expect($after->last_message_preview)->toBe($before->last_message_preview);
    expect($after->last_message_at)->toBe($before->last_message_at);

    // The other participant of the conversation the uploader is in observes nothing: no
    // message batch, and no attachment they can name.
    $batches = sync($asha, [$cid => 0])['d']['batches'];

    foreach ($batches as $batch) {
        expect($batch['messages'])->toBe([]);
    }

    // The row exists, unbound, and belongs to the uploader alone.
    $attachment = Attachment::query()->firstOrFail();
    expect($attachment->message_id)->toBeNull();
    expect((int) $attachment->id)->toBe($response->json('attachment.id'));
});

it('discards a conversation id in the metadata and checks no participation', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    // Asha names Ravi's DM in her upload; she is a participant, so the value being ignored is
    // not observable that way. A conversation she is NOT in is: the upload succeeds
    // identically, proving no participation check ran.
    ['token' => $mira, 'user' => $miraUser] = signIn('mira@example.com', 'mira_s');

    $response = Fx::post(
        $mira,
        Fx::meta('image', ['conversation_id' => $cid]),
        Fx::upload(Fx::jpeg(80, 60), 'p.jpg'),
        Fx::thumb(),
    )->assertCreated();

    $attachment = Attachment::query()->findOrFail($response->json('attachment.id'));

    expect($attachment->message_id)->toBeNull();
    expect((int) $attachment->uploader_id)->toBe((int) $miraUser->id);

    // A nonexistent conversation is discarded on exactly the same terms.
    Fx::post($asha, Fx::meta('image', ['conversation_id' => 999_999]), Fx::upload(Fx::jpeg(80, 60), 'p.jpg'), Fx::thumb())
        ->assertCreated();
});

it('records the authenticated uploader when the payload names someone else', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha_id' => $ashaId] = pair();

    $response = Fx::post(
        $ravi,
        Fx::meta('image', ['uploader_id' => $ashaId, 'user_id' => $ashaId]),
        Fx::upload(Fx::jpeg(80, 60), 'p.jpg'),
        Fx::thumb(),
    )->assertCreated();

    expect((int) Attachment::query()->findOrFail($response->json('attachment.id'))->uploader_id)->toBe($raviId);
});

it('retains nothing from an unauthenticated upload', function () {
    $this->withHeader('Accept', 'application/json')->post('/api/v1/attachments', [
        'meta' => json_encode(Fx::meta('image')),
        'file' => Fx::upload(Fx::jpeg(80, 60), 'p.jpg'),
        'thumb' => Fx::thumb(),
    ])->assertStatus(401);

    expect(Attachment::count())->toBe(0);
    expect(Fx::storedFiles())->toBe([]);
});

it('returns every field the message wire object will carry, and only those', function () {
    ['token' => $token] = signIn();

    $response = Fx::post(
        $token,
        Fx::meta('video', ['width' => 1280, 'height' => 720, 'duration_ms' => 8_000]),
        Fx::upload(Fx::mp4Video(), 'clip.mp4', 'video/mp4'),
        Fx::thumb(),
    )->assertCreated();

    // The sender renders its own pending bubble from this response alone and issues no further
    // request before dispatching its send -- so the key set is the wire object's, exactly,
    // with no URL and no storage location.
    expect(array_keys($response->json('attachment')))->toBe([
        'id', 'kind', 'mime', 'size', 'width', 'height', 'duration_ms', 'blurhash',
        'filename', 'animated', 'borderless', 'evicted',
    ]);

    // Present and NULL on a kind whose sender named nothing -- a video from a visual picker
    // has no user-meaningful name behind it.
    expect($response->json('attachment.filename'))->toBeNull();

    expect($response->json('attachment.kind'))->toBe('video');
    expect($response->json('attachment.mime'))->toBe('video/mp4');
    expect($response->json('attachment.width'))->toBe(1280);
    expect($response->json('attachment.height'))->toBe(720);
    expect($response->json('attachment.duration_ms'))->toBe(8_000);
    expect($response->json('attachment.blurhash'))->toBe(Fx::BLURHASH);
    expect($response->json('attachment.animated'))->toBeFalse();
    expect($response->json('attachment.borderless'))->toBeFalse();
    expect($response->json('attachment.evicted'))->toBeFalse();
});

it('refuses a kind it does not recognise', function () {
    ['token' => $token] = signIn();

    Fx::post($token, ['upload_key' => (string) Str::uuid(), 'kind' => 'sticker'], Fx::upload(Fx::pdf(), 'x.pdf'))
        ->assertStatus(422)
        ->assertJsonPath('error.fields.kind', ['unsupported']);

    Fx::post($token, ['upload_key' => (string) Str::uuid()], Fx::upload(Fx::pdf(), 'x.pdf'))
        ->assertStatus(422)
        ->assertJsonPath('error.fields.kind', ['unsupported']);

    expect(Attachment::count())->toBe(0);
});

it('refuses an upload carrying no file at all', function () {
    ['token' => $token] = signIn();

    Fx::post($token, Fx::meta('document'), null)
        ->assertStatus(422)
        ->assertJsonPath('error.fields.file', ['required']);

    expect(Fx::storedFiles())->toBe([]);
});
