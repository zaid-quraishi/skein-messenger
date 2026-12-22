<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Tests\Support\Download;
use Tests\Support\Media;

beforeEach(function (): void {
    Storage::fake('local');
    config(['skein.media.accel' => false]);
});

it('varies the original on Authorization', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    $attachment = Media::attachment((int) $raviUser->id);
    Download::place($attachment);

    // Without `Vary: Authorization` the browser's HTTP cache keys purely on the URL, so on a
    // shared computer the next signed-in account (or no account at all) gets a cache HIT of
    // ravi's fetch of this same attachment id.
    Download::original($ravi, $attachment->id)->assertOk()->assertHeader('Vary', 'Authorization');
});

it('refuses a removed member the original and the thumbnail, identically to one that does not exist', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    $attachment = Media::attachment((int) $raviUser->id);
    Download::place($attachment);
    Media::send($ravi, $cid, $attachment->id)->assertStatus(201);

    // While she is a member the bytes are hers, and so is the picture.
    Download::original($asha, $attachment->id)->assertOk();
    Download::thumb($asha, $attachment->id)->assertOk();

    $this->withToken($ravi)
        ->deleteJson("/api/v1/conversations/{$cid}/participants/{$ashaUser->id}")
        ->assertNoContent();

    // The row she synced while she was a member is untouched on her device, and confers
    // nothing.
    $absent = Download::original($asha, 999999)->assertNotFound()->json();

    expect(Download::original($asha, $attachment->id)->assertNotFound()->json())->toBe($absent)
        ->and(Download::thumb($asha, $attachment->id)->assertNotFound()->json())->toBe($absent)
        ->and($absent['error']['code'])->toBe('attachment_not_found');
});

it('fails identically for a non-participant and for an identifier matching nothing', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();
    ['token' => $bo] = signIn('bo@example.com', 'bo_carter');

    $attachment = Media::attachment($raviId);
    Download::place($attachment);
    Media::send($ravi, $cid, $attachment->id)->assertStatus(201);

    $outsider = Download::original($bo, $attachment->id)->assertNotFound();
    $nothing = Download::original($bo, 999999)->assertNotFound();

    // Identical in classification and in every field returned: a client cannot tell "this
    // exists and is not yours" from "this does not exist".
    expect($outsider->json())->toBe($nothing->json())
        ->and($outsider->json('error.code'))->toBe('attachment_not_found')
        ->and(Download::thumb($bo, $attachment->id)->assertNotFound()->json())->toBe($nothing->json());
});

it('serves an unbound attachment to its uploader and hides it from everyone else', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha] = pair();

    $attachment = Media::attachment($raviId);
    Download::place($attachment, 'the original bytes');

    // Nothing has been sent: `message_id` is null, so there is no conversation and no
    // participation to consult. This is what lets a sender render its own outgoing bubble from
    // the server copy when the local file is gone.
    expect((string) Download::original($ravi, $attachment->id)->assertOk()->streamedContent())
        ->toBe('the original bytes');

    Download::original($asha, $attachment->id)->assertNotFound();
    Download::thumb($asha, $attachment->id)->assertNotFound();
});

it('re-evaluates participation on every request rather than caching the first decision', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha] = signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertStatus(201)->json('conversation.id');

    $attachment = Media::attachment((int) $raviUser->id);
    Download::place($attachment, 'the original bytes');
    Media::send($ravi, $cid, $attachment->id)->assertStatus(201);

    expect((string) Download::original($asha, $attachment->id)->assertOk()->streamedContent())
        ->toBe('the original bytes');

    $this->withToken($asha)->deleteJson("/api/v1/conversations/{$cid}/participants/me")->assertNoContent();

    // Same process, same attachment, same token: only the participation changed, and no
    // authorisation cached from the successful download survives it.
    Download::original($asha, $attachment->id)->assertNotFound();
    Download::thumb($asha, $attachment->id)->assertNotFound();
});

it('never answers a non-participant with 403 or with 410', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();
    ['token' => $bo] = signIn('bo@example.com', 'bo_carter');

    $attachment = Media::attachment($raviId);
    Download::place($attachment);
    Media::send($ravi, $cid, $attachment->id)->assertStatus(201);

    // The budget reclaims it. The row is now in the one state that has a status of its own,
    // which is exactly when an outsider must not learn anything.
    DB::update('UPDATE attachments SET storage_key = NULL, evicted_at = now() WHERE id = ?', [$attachment->id]);

    $outsider = Download::original($bo, $attachment->id)->assertNotFound();

    expect($outsider->json())->toBe(Download::original($bo, 999999)->assertNotFound()->json());

    // ...and 410 is reachable, but only by a participant of a live message, so it never
    // becomes an oracle for what other people have uploaded.
    Download::original($ravi, $attachment->id)
        ->assertStatus(410)
        ->assertJsonPath('error.code', 'attachment_evicted');
});

it('refuses both routes from the moment the delete commits, without waiting for a sweep', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'asha' => $asha, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId);
    Download::place($attachment);
    $id = (int) Media::send($ravi, $cid, $attachment->id, d: ['body' => 'sunset'])
        ->assertStatus(201)->json('d.message_id');

    Download::original($asha, $attachment->id)->assertOk();

    $this->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    // Under any authorisation: the sender's own, and the recipient's.
    foreach ([$ravi, $asha] as $token) {
        Download::original($token, $attachment->id)->assertNotFound()
            ->assertJsonPath('error.code', 'attachment_not_found');
        Download::thumb($token, $attachment->id)->assertNotFound()
            ->assertJsonPath('error.code', 'attachment_not_found');
    }

    // The bytes are still on disk and the row still names them.
    $disk = Download::disk();
    $row = DB::table('attachments')->find($attachment->id);

    expect($disk->exists((string) $attachment->storage_key))->toBeTrue()
        ->and($disk->exists((string) $attachment->thumb_key))->toBeTrue()
        ->and($row->storage_key)->not->toBeNull()
        ->and($row->evicted_at)->toBeNull();
});

it('refuses an identifier that is not a number the same way as one that is', function () {
    ['ravi' => $ravi] = pair();

    $nothing = Download::original($ravi, 999999)->assertNotFound()->json();

    // `(int) 'abc'` is 0 and `(int) '7-or-so'` is 7: a handler that cast first and asked
    // questions later would resolve the second to somebody's attachment. The gate refuses
    // anything that is not wholly a positive integer before it reaches the database at all.
    foreach (['abc', '0', '-1'] as $malformed) {
        expect(Download::original($ravi, $malformed)->assertNotFound()->json())->toBe($nothing);
    }
});
