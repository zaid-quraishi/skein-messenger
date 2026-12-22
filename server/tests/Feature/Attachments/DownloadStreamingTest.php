<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Tests\Feature\Attachments\MediaFixtures as Fx;
use Tests\Support\Download;
use Tests\Support\Media;

beforeEach(function (): void {
    Storage::fake('local');
    config(['skein.media.accel' => false]);
});

it('returns exactly the requested bytes of a video with a content range describing them', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    $size = 20 * 1024 * 1024;
    $attachment = Media::attachment($raviId, 'video', ['size' => $size]);
    Download::fill((string) $attachment->storage_key, $size);
    Media::send($ravi, $cid, $attachment->id)->assertStatus(201);

    $response = Download::original($asha, $attachment->id, ['Range' => 'bytes=1048576-2097151'])
        ->assertStatus(206);

    $body = (string) $response->streamedContent();

    expect(strlen($body))->toBe(1_048_576)
        ->and($body)->toBe(Download::pattern(1_048_576, 1_048_576))
        // The range it returned, and the full length of the original.
        ->and($response->headers->get('Content-Range'))->toBe("bytes 1048576-2097151/{$size}")
        ->and($response->headers->get('Content-Length'))->toBe('1048576');
});

it('advertises that ranges are accepted on a full response', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    $size = 20 * 1024 * 1024;
    $attachment = Media::attachment($raviId, 'video', ['size' => $size]);
    Download::fill((string) $attachment->storage_key, $size);
    Media::send($ravi, $cid, $attachment->id)->assertStatus(201);

    $response = Download::original($asha, $attachment->id)->assertOk();

    // The whole original, and the advertisement a player needs before it can seek on a later
    // request.
    expect($response->headers->get('Accept-Ranges'))->toBe('bytes')
        ->and($response->headers->get('Content-Length'))->toBe((string) $size)
        ->and($response->headers->has('Content-Range'))->toBeFalse();
});

it('refuses a range beginning past the end with 416 and no partial body', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId, 'video', ['size' => 4096]);
    Download::fill((string) $attachment->storage_key, 4096);
    Media::send($ravi, $cid, $attachment->id)->assertStatus(201);

    // Both spellings of "past the end": an open-ended range, which is what a resuming client
    // sends, and a closed one.
    foreach (['bytes=99999999-', 'bytes=99999999-100000000'] as $range) {
        $response = Download::original($asha, $attachment->id, ['Range' => $range])->assertStatus(416);

        expect($response->getContent())->toBe('')
            ->and($response->headers->get('Content-Range'))->toBe('bytes */4096');
    }
});

it('answers a request naming several ranges with the complete representation', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId, 'video', ['size' => 4096]);
    Download::fill((string) $attachment->storage_key, 4096);
    Media::send($ravi, $cid, $attachment->id)->assertStatus(201);

    // A single 200 rather than a multipart/byteranges body: clients fall back correctly and a
    // multipart encoder earns nothing here.
    $response = Download::original($asha, $attachment->id, ['Range' => 'bytes=0-99,200-299'])->assertOk();

    expect((string) $response->streamedContent())->toBe(Download::pattern(0, 4096))
        ->and($response->headers->has('Content-Range'))->toBeFalse();
});

it('serves a download byte-identical to the upload for every kind it does not process', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $cases = [
        ['video', Fx::mp4Video(), 'clip.mp4', Fx::thumb(), 'media'],
        ['document', Fx::pdf(), 'contract.pdf', null, 'media'],
        ['voice', Fx::oggOpus(), 'note.ogg', null, 'voice'],
    ];

    foreach ($cases as [$kind, $bytes, $name, $thumb, $type]) {
        $id = (int) Fx::post($ravi, Fx::meta($kind), Fx::upload($bytes, $name), $thumb)
            ->assertStatus(201)->json('attachment.id');

        Media::send($ravi, $cid, $id, type: $type)->assertStatus(201);

        $downloaded = (string) Download::original($asha, $id)->assertOk()->streamedContent();

        // The checksum taken before the upload matches the one taken after the download. Only
        // images are re-encoded; everything else is stored, and served, byte for byte.
        expect(md5($downloaded))->toBe(md5($bytes), "{$kind} round-trip")
            ->and(strlen($downloaded))->toBe(strlen($bytes));
    }
});

it('serves a document as a saved download with sniffing disabled', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    // SVG: the canonical "a browser would render this, and it can carry script" upload.
    $document = Media::attachment($raviId, 'document', ['mime' => 'image/svg+xml']);
    Download::place($document, '<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>');
    Media::send($ravi, $cid, $document->id)->assertStatus(201);

    $response = Download::original($asha, $document->id)->assertOk();

    // Saved rather than displayed, with nothing left that could execute in the viewer's
    // origin.
    expect($response->headers->get('Content-Disposition'))->toBe('attachment')
        ->and($response->headers->get('X-Content-Type-Options'))->toBe('nosniff')
        ->and($response->headers->get('Content-Type'))->toBe('image/svg+xml');

    // Every other kind is inline: a photograph is meant to be looked at.
    $image = Media::attachment($raviId);
    Download::place($image);
    Media::send($ravi, $cid, $image->id)->assertStatus(201);

    expect(Download::original($asha, $image->id)->assertOk()->headers->get('Content-Disposition'))
        ->toBe('inline');
});

it('reports an evicted original as gone while its thumbnail keeps serving', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);
    Download::place($attachment);
    Media::send($ravi, $cid, $attachment->id)->assertStatus(201);

    // Exactly what the budget sweep leaves behind: the key nulled, the time stamped,
    // `thumb_key` untouched.
    DB::update('UPDATE attachments SET storage_key = NULL, evicted_at = now() WHERE id = ?', [$attachment->id]);

    $gone = Download::original($asha, $attachment->id)->assertStatus(410);

    expect($gone->json('error.code'))->toBe('attachment_evicted')
        // The house envelope, not an empty body and nothing resembling a file.
        ->and($gone->json())->toHaveKey('error.message')
        ->and($gone->headers->get('Content-Type'))->toContain('application/json')
        ->and($gone->headers->has('X-Accel-Redirect'))->toBeFalse();

    $thumb = Download::thumb($asha, $attachment->id)->assertOk();

    expect($thumb->headers->get('Content-Type'))->toBe('image/jpeg')
        ->and(strlen((string) $thumb->streamedContent()))->toBeGreaterThan(0);
});

it('caches privately and forever, and mints no ETag, on both routes', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);
    Download::place($attachment);
    Media::send($ravi, $cid, $attachment->id)->assertStatus(201);

    foreach ([Download::original($asha, $attachment->id), Download::thumb($asha, $attachment->id)] as $response) {
        $response->assertOk();

        // Asserted as directives rather than as a string: Symfony's header bag reorders them,
        // and it is the policy that matters. `private` is the mandatory one --
        // participant-gated content must never enter a shared cache.
        expect($response->headers->getCacheControlDirective('private'))->toBeTrue()
            ->and($response->headers->getCacheControlDirective('immutable'))->toBeTrue()
            ->and($response->headers->getCacheControlDirective('max-age'))->toBe('31536000')
            // An ETag is a hash, and hashing 25 MB per request answers a question with one
            // possible answer: the bytes are written once and never rewritten. `Last-Modified`
            // is what `If-Range` needs.
            ->and($response->headers->has('ETag'))->toBeFalse()
            ->and($response->headers->has('Last-Modified'))->toBeTrue();
    }
});

it('hands the path to nginx with the headers a client sees, and only after authorising', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();
    ['token' => $bo] = signIn('bo@example.com', 'bo_carter');

    config(['skein.media.accel' => true]);

    $attachment = Media::attachment($raviId, 'video');
    Download::place($attachment);
    Media::send($ravi, $cid, $attachment->id)->assertStatus(201);

    $response = Download::original($asha, $attachment->id)->assertOk();

    expect($response->headers->get('X-Accel-Redirect'))->toBe('/__media/'.$attachment->storage_key)
        ->and($response->getContent())->toBe('')
        ->and($response->headers->get('Content-Type'))->toBe('video/mp4')
        ->and($response->headers->get('Content-Disposition'))->toBe('inline')
        ->and($response->headers->getCacheControlDirective('private'))->toBeTrue()
        ->and($response->headers->getCacheControlDirective('immutable'))->toBeTrue()
        ->and($response->headers->get('X-Content-Type-Options'))->toBe('nosniff')
        // The thumbnail rides the same location under its sibling key.
        ->and(Download::thumb($asha, $attachment->id)->assertOk()->headers->get('X-Accel-Redirect'))
        ->toBe('/__media/'.$attachment->thumb_key);

    $refused = Download::original($bo, $attachment->id)->assertNotFound();

    expect($refused->headers->has('X-Accel-Redirect'))->toBeFalse();

    // ...and so is the 410, which is a response about bytes that are not there.
    DB::update('UPDATE attachments SET storage_key = NULL, evicted_at = now() WHERE id = ?', [$attachment->id]);

    expect(Download::original($asha, $attachment->id)->assertStatus(410)->headers->has('X-Accel-Redirect'))
        ->toBeFalse();
});
