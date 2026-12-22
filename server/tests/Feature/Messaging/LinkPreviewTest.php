<?php

declare(strict_types=1);

use App\Jobs\FanOutMessage;
use App\Jobs\SendPushNotification;
use App\Jobs\UnfurlLink;
use App\Support\MessageSerialiser;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;
use Illuminate\Support\Facades\Storage;
use Tests\Feature\Attachments\MediaFixtures;
use Tests\Support\Sweeps;
use Tests\Support\Unfurl;

/*
 * Link previews
 *
 * The feature's own behaviour: the send path stays clean, the write is a revision bump and not
 * an edit, one message causes one fetch, and the object is the same object on every path that
 * serialises a message row.
 */

beforeEach(function (): void {
    Queue::fake([UnfurlLink::class, FanOutMessage::class, SendPushNotification::class]);
    Storage::fake(config('skein.media.disk'));
});

it('acknowledges a send carrying a URL with no preview and no fetch on the send path', function () {
    $fetcher = Unfurl::install()->page('https://example.com/post', Unfurl::html('Hello'));

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $ack = send($ravi, $cid, 'look at https://example.com/post')->assertStatus(201);

    // The acknowledgement is the send's own five keys. There is no `link_preview` on it and
    // there never will be: the fetch has not happened, and the ack must not wait for a
    // stranger's web server.
    expect($ack->json('d'))->not->toHaveKey('link_preview')
        ->and($ack->json('d.rev'))->toBe(1);

    expect($fetcher->requests)->toBe([]);

    Queue::assertPushed(UnfurlLink::class, 1);
    Queue::assertPushed(UnfurlLink::class,
        fn (UnfurlLink $job): bool => $job->messageId === (int) $ack->json('d.message_id'));
});

it('queues no unfurl for a body with no URL', function () {
    Unfurl::install();

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    send($ravi, $cid, 'no links here, just example.com in prose')->assertStatus(201);

    Queue::assertNotPushed(UnfurlLink::class);
});

it('writes the preview as a rev bump and not as an edit', function () {
    $fetcher = Unfurl::install()->page(
        'https://example.com/post',
        Unfurl::html('The Title', 'The description.'),
    );

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'read https://example.com/post')->json('d.message_id');

    // The three chat-list fields, captured BEFORE and diffed after: "does not alter the
    // chat-list preview text" is a byte comparison or it is nothing.
    $denormalisation = fn (): array => (array) DB::table('conversations')
        ->select('last_message_preview', 'last_message_at', 'last_message_sender_id')
        ->find($cid);

    $conversationBefore = DB::table('conversations')->find($cid);
    $denormalisationBefore = $denormalisation();

    // A fresh fake over EVERYTHING, taken here, so what is asserted below is what THE JOB
    // dispatched and not what the send did.
    Queue::fake();

    Unfurl::run($id);

    $message = DB::table('messages')->find($id);
    $conversation = DB::table('conversations')->find($cid);
    $preview = DB::table('link_previews')->where('message_id', $id)->first();

    expect($preview)->not->toBeNull()
        ->and($preview->url)->toBe('https://example.com/post')
        ->and($preview->title)->toBe('The Title')
        ->and($preview->description)->toBe('The description.')
        // Each advanced by exactly one: the ordinary rule, applied to a write to a message
        // row.
        ->and((int) $message->rev)->toBe((int) $conversationBefore->last_rev + 1)
        ->and((int) $conversation->last_rev)->toBe((int) $conversationBefore->last_rev + 1)
        // ...and the six things that do not happen.
        ->and($message->edited_at)->toBeNull()
        ->and((int) $conversation->last_seq)->toBe((int) $conversationBefore->last_seq)
        ->and($denormalisation())->toBe($denormalisationBefore);

    // A decoration must not make a message announce itself twice, or wake a phone because
    // somebody's web server answered.
    Queue::assertNotPushed(FanOutMessage::class);
    Queue::assertNotPushed(SendPushNotification::class);
    Queue::assertNothingPushed();

    expect($fetcher->requests)->toHaveCount(1);
});

it('fetches exactly once for a body carrying five URLs, and unfurls the first', function () {
    $fetcher = Unfurl::install()
        ->page('https://one.example.com/a', Unfurl::html('First'))
        ->page('https://two.example.com/b', Unfurl::html('Second'));

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $body = 'https://one.example.com/a and https://two.example.com/b and '
        .'https://three.example.com/c https://four.example.com/d https://five.example.com/e';

    $id = (int) send($ravi, $cid, $body)->json('d.message_id');

    Unfurl::run($id);

    expect($fetcher->requests)->toHaveCount(1)
        ->and($fetcher->requests[0]['url'])->toBe('https://one.example.com/a')
        ->and(DB::table('link_previews')->count())->toBe(1)
        ->and(DB::table('link_previews')->where('message_id', $id)->first()->title)->toBe('First');
});

it('ends the unfurled URL at a bidi control, exactly where the clients end the link', function (string $control) {
    $fetcher = Unfurl::install()->page('https://example.com', Unfurl::html('The drawn link'));

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, "see https://example.com{$control}moc.live")->assertCreated()->json('d.message_id');

    // The body keeps the control: this is about where the URL ends, not about what a body may
    // hold.
    expect(DB::table('messages')->where('id', $id)->value('body'))->toContain($control);

    Unfurl::run($id);

    expect($fetcher->requests)->toHaveCount(1)
        ->and($fetcher->requests[0]['url'])->toBe('https://example.com')
        ->and(DB::table('link_previews')->where('message_id', $id)->value('url'))->toBe('https://example.com');
})->with([
    'U+200E left-to-right mark' => "\u{200E}",
    'U+200F right-to-left mark' => "\u{200F}",
    'U+202A left-to-right embedding' => "\u{202A}",
    'U+202E right-to-left override' => "\u{202E}",
    'U+2066 left-to-right isolate' => "\u{2066}",
    'U+2069 pop directional isolate' => "\u{2069}",
]);

it('writes a row with null description and null image for a page carrying only a title', function () {
    Unfurl::install()->page('https://example.com/bare', Unfurl::html('Only A Title', ogTitle: false));

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'https://example.com/bare')->json('d.message_id');

    Unfurl::run($id);

    $preview = DB::table('link_previews')->where('message_id', $id)->first();

    // The `<title>` fallback, and two honest nulls rather than an absent row: a page offering
    // only a title still yields a renderable card.
    expect($preview->title)->toBe('Only A Title')
        ->and($preview->description)->toBeNull()
        ->and($preview->image_key)->toBeNull();
});

it('truncates a title and a description to their bounds on ingest', function () {
    Unfurl::install()->page(
        'https://example.com/long',
        Unfurl::html(str_repeat('é', 400), str_repeat('ü', 900)),
    );

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'https://example.com/long')->json('d.message_id');

    Unfurl::run($id);

    $preview = DB::table('link_previews')->where('message_id', $id)->first();

    // CODE POINTS, not bytes -- these characters are two bytes each, so a byte-wise truncation
    // would store half the number and could split one.
    expect(mb_strlen($preview->title))->toBe(config('skein.preview.title_max'))
        ->and(mb_strlen($preview->description))->toBe(config('skein.preview.description_max'));
});

it('writes no row and does not fail the message for a host that cannot be reached, one that errors, and one with no metadata', function () {
    $fetcher = Unfurl::install()
        // Nothing registered for `unreachable` -- a connection that goes nowhere.
        ->respond('https://errors.example.com/x', 500, ['content-type' => 'text/html'], ['<html></html>'])
        ->page('https://bare.example.com/x', '<!doctype html><html><head></head><body>nothing</body></html>');

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $ids = [];

    foreach (['https://unreachable.example.com/x', 'https://errors.example.com/x', 'https://bare.example.com/x'] as $url) {
        $ids[] = (int) send($ravi, $cid, "see {$url}")->assertStatus(201)->json('d.message_id');
    }

    $revBefore = (int) DB::table('conversations')->find($cid)->last_rev;

    foreach ($ids as $id) {
        Unfurl::run($id);
    }

    // Three refusals, three complete messages, no rows, and NO REVISION SPENT -- a refused
    // fetch is not an event any device needs to hear about.
    expect(DB::table('link_previews')->count())->toBe(0)
        ->and((int) DB::table('conversations')->find($cid)->last_rev)->toBe($revBefore)
        ->and(DB::table('messages')->whereIn('id', $ids)->whereNull('deleted_at')->count())->toBe(3)
        ->and($fetcher->requests)->toHaveCount(3);
});

it('re-encodes the preview image, strips its metadata, and never hands out the third-party URL', function () {
    $source = MediaFixtures::jpegWithExif(60, 40);

    // The fixture is only worth anything if it starts out carrying what the re-encode is
    // supposed to destroy.
    expect(MediaFixtures::exifOf($source))->toHaveKeys(['GPSLatitude', 'GPSLongitude', 'Make', 'Model']);

    Unfurl::install()
        ->page('https://example.com/post', Unfurl::html('Titled', 'Described', 'https://cdn.example.com/hero.jpg'))
        ->image('https://cdn.example.com/hero.jpg', $source);

    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'https://example.com/post')->json('d.message_id');

    Unfurl::run($id);

    $key = DB::table('link_previews')->where('message_id', $id)->first()->image_key;
    $stored = Storage::disk(config('skein.media.disk'))->get($key);

    $exif = MediaFixtures::exifOf($stored);

    // Not byte-identical, so the re-encode ran; and none of the four facts the source carried
    // survived it. `ImageProcessingTest`'s assertion, applied to an image that came from a
    // STRANGER rather than from a user -- which is the case where the tags are somebody else's
    // choice entirely.
    expect($key)->toStartWith('link/')
        ->and($stored)->not->toBe($source)
        ->and($exif)->not->toHaveKey('GPSLatitude')
        ->and($exif)->not->toHaveKey('GPSLongitude')
        ->and($exif)->not->toHaveKey('Make')
        ->and($exif)->not->toHaveKey('Model')
        ->and($exif)->not->toHaveKey('DateTimeOriginal');

    $wire = MessageSerialiser::one(DB::table('messages')->find($id));

    // The wire NEVER names cdn.example.com: hotlinking would turn every recipient's render
    // into a beacon back to the page they were sent.
    expect($wire['link_preview']['image'])->not->toContain('cdn.example.com')
        ->and($wire['link_preview']['image'])->toContain('/api/v1/link-images/');

    // ...and the product's own route serves the bytes to an authenticated reader.
    $this->withToken($asha)
        ->get(parse_url($wire['link_preview']['image'], PHP_URL_PATH))
        ->assertOk()
        ->assertHeader('Content-Type', 'image/jpeg')
        ->assertHeader('Vary', 'Authorization');
});

it('writes the preview without an image when the image fetch is refused', function () {
    Unfurl::install()->page(
        'https://example.com/post',
        // A private address behind the og:image: refused by the same guard the page passed,
        // and NOT fatal to the preview.
        Unfurl::html('Titled', 'Described', 'http://10.0.0.5/hero.jpg'),
    );

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'https://example.com/post')->json('d.message_id');

    Unfurl::run($id);

    $preview = DB::table('link_previews')->where('message_id', $id)->first();

    expect($preview->title)->toBe('Titled')
        ->and($preview->image_key)->toBeNull()
        ->and(Storage::disk(config('skein.media.disk'))->allFiles('link'))->toBe([]);
});

it('carries one identical link_preview object on msg.new, a sync batch and a history read, and none on a message without one', function () {
    Unfurl::install()->page('https://example.com/post', Unfurl::html('Shared Title', 'Shared description'));

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $withPreview = (int) send($ravi, $cid, 'sharing https://example.com/post now')->json('d.message_id');
    $without = (int) send($ravi, $cid, 'sharing nothing at all now')->json('d.message_id');

    Unfurl::run($withPreview);
    Unfurl::run($without);

    // 1. `msg.new`'s producer: the single-row path.
    $live = MessageSerialiser::one(DB::table('messages')->find($withPreview));

    // 2. A sync batch: the batched path, on a cold cursor.
    $batch = batchFor(sync($ravi), $cid);
    $synced = collect($batch['messages'])->firstWhere('id', $withPreview);
    $syncedWithout = collect($batch['messages'])->firstWhere('id', $without);

    // 3. A history read, through the third producer.
    $searched = searchApi($ravi, 'sharing')->assertOk()->json('results');
    $found = collect($searched)->pluck('message')->firstWhere('id', $withPreview);
    $foundWithout = collect($searched)->pluck('message')->firstWhere('id', $without);

    expect($live['link_preview'])->toBe([
        'url' => 'https://example.com/post',
        'title' => 'Shared Title',
        'description' => 'Shared description',
        'image' => null,
    ])
        ->and($synced['link_preview'])->toBe($live['link_preview'])
        ->and($found['link_preview'])->toBe($live['link_preview'])
        // Absent ENTIRELY on a message that holds none -- `reactions`' rule, not
        // `parent_message_id`'s -- on all three paths.
        ->and(MessageSerialiser::one(DB::table('messages')->find($without)))->not->toHaveKey('link_preview')
        ->and($syncedWithout)->not->toHaveKey('link_preview')
        ->and($foundWithout)->not->toHaveKey('link_preview');
});

it('carries no link_preview on a tombstone and releases the bytes it held', function () {
    Unfurl::install()
        ->page('https://example.com/post', Unfurl::html('Doomed', 'Description', 'https://cdn.example.com/hero.jpg'))
        ->image('https://cdn.example.com/hero.jpg', MediaFixtures::jpeg(60, 40));

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'https://example.com/post')->json('d.message_id');

    Unfurl::run($id);

    $key = DB::table('link_previews')->where('message_id', $id)->first()->image_key;

    expect(Storage::disk(config('skein.media.disk'))->exists($key))->toBeTrue();

    $this->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    // The row is gone inside the delete's own transaction, so the wire stops carrying it
    // immediately -- the tombstone IS the revocation.
    expect(DB::table('link_previews')->where('message_id', $id)->exists())->toBeFalse()
        ->and(MessageSerialiser::one(DB::table('messages')->find($id)))->not->toHaveKey('link_preview');

    // The BYTES go with the next sweep, which is the same delay a deleted attachment's already
    // accept, and for the same reason: a delete must not be able to hang on storage while
    // holding the conversation row.
    touch(Sweeps::disk()->path($key), time() - 7200);

    $this->artisan('skein:sweep-media')->assertSuccessful();

    expect(Storage::disk(config('skein.media.disk'))->exists($key))->toBeFalse();
});

it('leaves a live preview alone when the sweep runs', function () {
    Unfurl::install()
        ->page('https://example.com/post', Unfurl::html('Live', null, 'https://cdn.example.com/hero.jpg'))
        ->image('https://cdn.example.com/hero.jpg', MediaFixtures::jpeg(60, 40));

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'https://example.com/post')->json('d.message_id');

    Unfurl::run($id);

    $key = DB::table('link_previews')->where('message_id', $id)->first()->image_key;

    // Aged well past the reaper's grace, so only the live set can save it.
    touch(Sweeps::disk()->path($key), time() - 7200);

    $this->artisan('skein:sweep-media')->assertSuccessful();

    expect(Storage::disk(config('skein.media.disk'))->exists($key))->toBeTrue();
});

it('unfurls what the body says now, not what it said at dispatch', function () {
    $fetcher = Unfurl::install()->page('https://example.com/post', Unfurl::html('Original'));

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'https://example.com/post')->json('d.message_id');

    // Deleted between dispatch and execution: the job carries the id and re-reads, so there is
    // nothing to unfurl and nothing to write.
    $this->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    $revBefore = (int) DB::table('conversations')->find($cid)->last_rev;

    Unfurl::run($id);

    expect($fetcher->requests)->toBe([])
        ->and(DB::table('link_previews')->count())->toBe(0)
        ->and((int) DB::table('conversations')->find($cid)->last_rev)->toBe($revBefore);
});

it('writes nothing on a second run for a message that already has a preview', function () {
    $fetcher = Unfurl::install()->page('https://example.com/post', Unfurl::html('Once'));

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'https://example.com/post')->json('d.message_id');

    Unfurl::run($id);

    $rev = (int) DB::table('conversations')->find($cid)->last_rev;

    // The retry `$tries = 2` permits, after a run whose commit was never acknowledged. One
    // preview, one revision, one fetch.
    Unfurl::run($id);

    expect($fetcher->requests)->toHaveCount(1)
        ->and(DB::table('link_previews')->count())->toBe(1)
        ->and((int) DB::table('conversations')->find($cid)->last_rev)->toBe($rev);
});
