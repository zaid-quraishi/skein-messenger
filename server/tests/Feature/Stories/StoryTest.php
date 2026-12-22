<?php

declare(strict_types=1);

use App\Actions\Stories\SweepStories;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Route;
use Illuminate\Support\Facades\Storage;
use Illuminate\Testing\TestResponse;
use Tests\Feature\Attachments\MediaFixtures as Fx;

/*
 * Stories
 *
 * Three properties carry the surface. The AUDIENCE is one predicate — live DM, no block either
 * way, read time — and it is tested on every read alike, because a predicate that only the
 * snapshot applied would make the bytes route an oracle. The LIFETIME is 24 hours stamped
 * server-side, ended early only by the poster, and ended for real: hard deletion, rows then
 * files. VIEWING is reciprocal — the viewer's mark is the poster's list.
 */

function styText(string $token, string $body = 'hello from the strip', int $palette = 3): TestResponse
{
    return test()->withToken($token)->postJson('/api/v1/stories', ['body' => $body, 'palette' => $palette]);
}

function styImage(string $token, ?string $caption = null): TestResponse
{
    $payload = $caption === null ? [] : ['caption' => $caption];

    return test()->withToken($token)->post('/api/v1/stories', $payload + [
        'file' => Fx::upload(Fx::jpeg(900, 1600), 'status.jpg'),
    ]);
}

function stySnapshot(string $token): array
{
    return test()->withToken($token)->getJson('/api/v1/stories')->assertOk()->json();
}

beforeEach(function (): void {
    Storage::fake('local');
});

it('shows a story to DM peers and to nobody else, on every read alike', function () {
    ['ravi' => $ravi, 'asha' => $asha] = pair();
    ['token' => $stranger] = signIn('sty-stranger@example.com', 'sty_stranger');

    $id = (int) styText($ravi)->assertCreated()->json('story.id');

    // The DM peer sees it; the stranger's world is empty and every direct read folds into the
    // same 404 — existence is exactly as private as content.
    expect(stySnapshot($asha)['peers'][0]['stories'][0]['id'])->toBe($id);
    expect(stySnapshot($stranger)['peers'])->toBe([]);
    test()->withToken($stranger)->getJson("/api/v1/stories/{$id}/file")->assertNotFound();
    test()->withToken($stranger)->postJson("/api/v1/stories/{$id}/view")->assertNotFound();
});

it('hides stories the moment a block lands, in either direction', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId] = pair();

    $id = (int) styText($ravi)->assertCreated()->json('story.id');
    expect(stySnapshot($asha)['peers'])->toHaveCount(1);

    // The VIEWER blocks the poster: gone, at read time, no recompute anywhere.
    test()->withToken($asha)->putJson("/api/v1/blocks/{$raviId}")->assertNoContent();
    expect(stySnapshot($asha)['peers'])->toBe([]);
    test()->withToken($asha)->getJson("/api/v1/stories/{$id}/file")->assertNotFound();

    // Unblock restores; then the POSTER blocks the viewer: gone again.
    test()->withToken($asha)->deleteJson("/api/v1/blocks/{$raviId}")->assertNoContent();
    expect(stySnapshot($asha)['peers'])->toHaveCount(1);
    test()->withToken($ravi)->putJson("/api/v1/blocks/{$ashaId}")->assertNoContent();
    expect(stySnapshot($asha)['peers'])->toBe([]);
});

it('processes an image story and stamps every story 24 hours', function () {
    ['ravi' => $ravi, 'asha' => $asha] = pair();

    $story = styImage($ravi, caption: '  the view from here  ')->assertCreated()->json('story');

    expect($story['kind'])->toBe('image')
        ->and($story['width'])->toBeLessThanOrEqual(1600)
        ->and($story['height'])->toBeLessThanOrEqual(1600)
        ->and($story['body'])->toBe('the view from here');

    $row = DB::selectOne('SELECT storage_key, mime, expires_at, created_at FROM stories WHERE id = ?', [(int) $story['id']]);
    expect(Storage::disk('local')->exists((string) $row->storage_key))->toBeTrue()
        ->and((float) DB::scalar(
            'SELECT EXTRACT(EPOCH FROM (?::timestamptz - ?::timestamptz))',
            [$row->expires_at, $row->created_at],
        ))->toBe(86_400.0);

    test()->withToken($asha)->get('/api/v1/stories/'.$story['id'].'/file')
        ->assertOk()->assertHeader('Content-Type', (string) $row->mime)
        ->assertHeader('Vary', 'Authorization');
});

it('refuses a text story without a palette and an out-of-range palette alike', function () {
    ['ravi' => $ravi] = pair();

    test()->withToken($ravi)->postJson('/api/v1/stories', ['body' => 'no palette'])->assertStatus(422);
    styText($ravi, palette: 99)->assertStatus(422);
    expect((int) DB::scalar('SELECT count(*) FROM stories'))->toBe(0);
});

it('marks views idempotently, counts them for the poster, and names viewers to the poster alone', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId] = pair();

    $id = (int) styText($ravi)->assertCreated()->json('story.id');

    expect(stySnapshot($asha)['peers'][0]['stories'][0]['viewed'])->toBeFalse();

    test()->withToken($asha)->postJson("/api/v1/stories/{$id}/view")->assertNoContent();
    test()->withToken($asha)->postJson("/api/v1/stories/{$id}/view")->assertNoContent();

    expect(stySnapshot($asha)['peers'][0]['stories'][0]['viewed'])->toBeTrue()
        ->and(stySnapshot($ravi)['mine'][0]['view_count'])->toBe(1);

    $viewers = test()->withToken($ravi)->getJson("/api/v1/stories/{$id}/viewers")->assertOk()->json('viewers');
    expect($viewers)->toHaveCount(1)
        ->and((int) $viewers[0]['user_id'])->toBe($ashaId);

    // The viewer may not read the list — reciprocity runs poster-ward only — and the poster's
    // own view marks nothing.
    test()->withToken($asha)->getJson("/api/v1/stories/{$id}/viewers")->assertNotFound();
    test()->withToken($ravi)->postJson("/api/v1/stories/{$id}/view")->assertNoContent();
    expect((int) DB::scalar('SELECT count(*) FROM story_views WHERE story_id = ?', [$id]))->toBe(1);
});

it('hard-deletes on the poster\'s early delete: row, views, file, and the peer\'s read', function () {
    ['ravi' => $ravi, 'asha' => $asha] = pair();

    $story = styImage($ravi)->assertCreated()->json('story');
    $id = (int) $story['id'];
    $key = (string) DB::scalar('SELECT storage_key FROM stories WHERE id = ?', [$id]);

    test()->withToken($asha)->postJson("/api/v1/stories/{$id}/view")->assertNoContent();
    test()->withToken($asha)->deleteJson("/api/v1/stories/{$id}")->assertNotFound();
    test()->withToken($ravi)->deleteJson("/api/v1/stories/{$id}")->assertNoContent();

    expect((int) DB::scalar('SELECT count(*) FROM stories WHERE id = ?', [$id]))->toBe(0)
        ->and((int) DB::scalar('SELECT count(*) FROM story_views WHERE story_id = ?', [$id]))->toBe(0)
        ->and(Storage::disk('local')->exists($key))->toBeFalse();

    test()->withToken($asha)->getJson("/api/v1/stories/{$id}/file")->assertNotFound();
});

it('sweeps expired stories whole — rows, cascaded views, files, and orphans', function () {
    ['ravi' => $ravi, 'asha' => $asha] = pair();

    $due = (int) styImage($ravi)->assertCreated()->json('story.id');
    $fresh = (int) styText($ravi)->assertCreated()->json('story.id');
    $dueKey = (string) DB::scalar('SELECT storage_key FROM stories WHERE id = ?', [$due]);

    test()->withToken($asha)->postJson("/api/v1/stories/{$due}/view")->assertNoContent();
    DB::update("UPDATE stories SET expires_at = now() - interval '1 second' WHERE id = ?", [$due]);

    // An orphan under stories/ that no row names: the crash window's leftover. AGED past the
    // grace hour, because a YOUNG unnamed file is deliberately spared — it may be a post whose
    // row lands a millisecond later.
    Storage::disk('local')->put('stories/or/phan-file', 'stray');
    touch(Storage::disk('local')->path('stories/or/phan-file'), time() - 7_200);

    $counts = app(SweepStories::class)->handle();

    expect($counts['swept'])->toBe(1)->and($counts['failed_files'])->toBe(0);

    expect((int) DB::scalar('SELECT count(*) FROM stories WHERE id = ?', [$due]))->toBe(0)
        ->and((int) DB::scalar('SELECT count(*) FROM story_views WHERE story_id = ?', [$due]))->toBe(0)
        ->and(Storage::disk('local')->exists($dueKey))->toBeFalse()
        ->and(Storage::disk('local')->exists('stories/or/phan-file'))->toBeFalse()
        // The fresh story survives untouched, and an expired one is already invisible to every
        // read before the sweep even runs.
        ->and((int) DB::scalar('SELECT count(*) FROM stories WHERE id = ?', [$fresh]))->toBe(1);
});

it('confers no visibility through a shared group — only a DM is a relationship', function () {
    // Ravi and a groupmate share a GROUP and nothing else. Drop the predicate's `dm.type =
    // 'dm'` conjunct and every co-member of any room becomes story audience — this is the
    // boundary that keeps that a build failure.
    ['ravi' => $ravi] = pair();
    ['token' => $mate] = signIn('sty-groupmate@example.com', 'sty_groupmate');
    createGroup($ravi, ['sty_groupmate'])->assertCreated();

    $id = (int) styText($ravi)->assertCreated()->json('story.id');

    expect(stySnapshot($mate)['peers'])->toBe([]);
    test()->withToken($mate)->getJson("/api/v1/stories/{$id}/file")->assertNotFound();
    test()->withToken($mate)->postJson("/api/v1/stories/{$id}/view")->assertNotFound();
});

it('hides an expired story from every read BEFORE the sweep ever runs', function () {
    // The sweep is reclamation; invisibility is the `expires_at > now()` guard on the reads
    // themselves, and it must not wait for a scheduler tick.
    ['ravi' => $ravi, 'asha' => $asha] = pair();

    $id = (int) styText($ravi)->assertCreated()->json('story.id');
    DB::update("UPDATE stories SET expires_at = now() - interval '1 second' WHERE id = ?", [$id]);

    expect(stySnapshot($asha)['peers'])->toBe([])
        ->and(stySnapshot($ravi)['mine'])->toBe([]);
    test()->withToken($asha)->getJson("/api/v1/stories/{$id}/file")->assertNotFound();
    test()->withToken($asha)->postJson("/api/v1/stories/{$id}/view")->assertNotFound();
});

it('refuses an animated GIF, unaffected by the message path gaining animated images', function () {
    ['ravi' => $ravi] = pair();

    test()->withToken($ravi)->post('/api/v1/stories', [
        'file' => Fx::upload(Fx::animatedGif(), 'loop.gif'),
    ])->assertStatus(422);

    expect((int) DB::scalar('SELECT count(*) FROM stories'))->toBe(0);
});

it('caps a story image on the bytes as received and rate-limits the post route', function () {
    ['ravi' => $ravi] = pair();

    config()->set('skein.stories.max_bytes', 10);

    styImage($ravi)->assertStatus(422);
    expect((int) DB::scalar('SELECT count(*) FROM stories'))->toBe(0);

    // The named bucket exists and is the route's own — the registry names it.
    expect(Route::getRoutes()->getByName('stories.store')->middleware())
        ->toContain('throttle:story-post');
});
