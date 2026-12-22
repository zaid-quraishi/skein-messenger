<?php

declare(strict_types=1);

use App\Models\Attachment;
use Illuminate\Support\Facades\Storage;
use Tests\Feature\Attachments\MediaFixtures as Fx;
use Tests\Support\Download;
use Tests\Support\Media;

/*
 * `Content-Disposition` on a download
 *
 * A saved document keeps its name instead of becoming an attachment id. Three things are
 * asserted here and each is a rule rather than a detail:
 *
 * 1 `filename*` with RFC 5987 percent-encoding, never the bare `filename=` parameter.
 */

beforeEach(function (): void {
    Storage::fake('local');
    config(['skein.media.accel' => false]);
});

/**
 * A document uploaded under `$name` (or under none), sent, and downloaded by the other
 * participant -- the whole round trip in one line.
 *
 * The fixture is passed in rather than created here so that a test asserting several names
 * pays for one pair of users rather than one per name.
 *
 * @param  array{ravi: string, asha: string, cid: int, ravi_id: int, asha_id: int}  $fixture
 */
function dispositionOf(array $fixture, mixed $name = null): string
{
    $meta = Fx::meta('document', $name === null ? [] : ['filename' => $name]);

    $id = (int) Fx::post($fixture['ravi'], $meta, Fx::upload(Fx::pdf(), 'blob'))
        ->assertCreated()
        ->json('attachment.id');

    Media::send($fixture['ravi'], $fixture['cid'], $id)->assertStatus(201);

    return (string) Download::original($fixture['asha'], $id)->assertOk()->headers->get('Content-Disposition');
}

it('names the file in a well-formed content disposition whose type is attachment', function () {
    $disposition = dispositionOf(pair(), 'Quarterly Report.pdf');

    expect($disposition)->toBe("attachment; filename*=UTF-8''Quarterly%20Report.pdf");

    // The type comes first and is `attachment`; the name is a parameter on it and never a
    // replacement for it.
    expect(explode(';', $disposition)[0])->toBe('attachment');
});

it('omits the parameter entirely for an unnamed document and does not refuse it', function () {
    // Exactly `attachment`, with no trailing separator and no empty parameter: every
    // attachment created before names were recorded is this case, so it is the ordinary shape
    // rather than the degraded one.
    expect(dispositionOf(pair()))->toBe('attachment');
});

it('round-trips a name whose characters require percent-encoding', function () {
    $fixture = pair();

    $cases = [
        // Space, and the two characters that would end the parameter if they were emitted raw.
        'my report; version "2".pdf',
        // Non-Latin scripts, which is the entire reason `filename*` exists: the bare
        // `filename=` parameter is a Latin-1 quoted-string.
        'तिमाही रिपोर्ट.pdf',
        '四半期報告書.pdf',
        'résumé (final).pdf',
        // An emoji, which is four bytes and six percent-escapes.
        'notes 🎉.txt',
    ];

    foreach ($cases as $name) {
        $disposition = dispositionOf($fixture, $name);

        expect($disposition)->toStartWith("attachment; filename*=UTF-8''");

        $encoded = substr($disposition, strlen("attachment; filename*=UTF-8''"));

        // Decoding returns EXACTLY what was stored. The encoding is an encoding and not a
        // defence -- the sanitiser already ran, on ingest -- so the only thing asserted of it
        // is that it is lossless.
        expect(rawurldecode($encoded))->toBe($name);

        // No raw character that is structure in a header field.
        expect($encoded)->not->toContain(' ')
            ->and($encoded)->not->toContain('"')
            ->and($encoded)->not->toContain(';')
            ->and($encoded)->not->toContain(',');
    }
});

it('never serves a document inline, named or not', function () {
    $fixture = pair();

    foreach (['contract.pdf', null] as $name) {
        $disposition = dispositionOf($fixture, $name);

        expect($disposition)->toStartWith('attachment')
            ->and($disposition)->not->toContain('inline');
    }
});

it('carries the header on the nginx path too, where the bytes are pushed by nginx', function () {
    config(['skein.media.accel' => true]);

    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) Fx::post($ravi, Fx::meta('document', ['filename' => 'contract v2.pdf']), Fx::upload(Fx::pdf(), 'blob'))
        ->assertCreated()
        ->json('attachment.id');

    Media::send($ravi, $cid, $id)->assertStatus(201);

    $response = Download::original($asha, $id)->assertOk();

    // PHP writes the header and hands the path over; nginx forwards what PHP set. Both
    // branches build from ONE `$headers` array, which is what makes this true rather than a
    // coincidence of two similar code paths.
    expect($response->headers->get('X-Accel-Redirect'))
        ->toBe('/__media/'.Attachment::query()->findOrFail($id)->storage_key)
        ->and($response->getContent())->toBe('')
        ->and($response->headers->get('Content-Disposition'))
        ->toBe("attachment; filename*=UTF-8''contract%20v2.pdf")
        ->and($response->headers->get('Content-Type'))->toBe('application/pdf')
        ->and($response->headers->get('X-Content-Type-Options'))->toBe('nosniff');
});

it('leaves a thumbnail unnamed even when its original carries a name', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    // An image, because documents have no thumbnails. The name rides the same meta field
    // whatever the kind derives to.
    $id = (int) Fx::post(
        $ravi,
        Fx::meta('image', ['filename' => 'holiday.jpg']),
        Fx::upload(Fx::jpeg(120, 90), 'blob'),
        Fx::thumb(),
    )->assertCreated()->json('attachment.id');

    Media::send($ravi, $cid, $id)->assertStatus(201);

    expect(Download::original($asha, $id)->assertOk()->headers->get('Content-Disposition'))
        ->toBe("inline; filename*=UTF-8''holiday.jpg");

    // The thumbnail is a DIFFERENT file: a derived rendering the server made, in its own
    // format family. Naming it with the original's name would be a small lie told in a header,
    // and nothing saves a thumbnail under a name.
    expect(Download::thumb($asha, $id)->assertOk()->headers->get('Content-Disposition'))
        ->toBe('inline');
});
