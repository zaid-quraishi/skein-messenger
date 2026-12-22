<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Stories\PostStory;
use App\Exceptions\ApiException;
use App\Http\Controllers\Controller;
use App\Support\Present;
use App\Support\StoryAudience;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Symfony\Component\HttpFoundation\Response;
use Symfony\Component\HttpFoundation\StreamedResponse;

/**
 * The status surface: one snapshot, one bytes route, one idempotent view write, a poster-only
 * viewers list, and a poster-only hard delete. Every read interpolates
 * `StoryAudience::visible()` — one predicate, evaluated at request time — so the audience
 * cannot drift between surfaces, and every refusal folds into the same 404 (a story's existence
 * is exactly as private as its content).
 */
class StoryController extends Controller
{
    public function store(Request $request, PostStory $post): Response
    {
        $userId = (int) $request->user()?->id;

        $story = $request->hasFile('file')
            ? $post->image($userId, $request->file('file'), $request->input('caption'))
            : $post->text($userId, $request->input('body'), $request->input('palette'));

        return response()->json(['story' => $story], 201);
    }

    /**
     * The whole visible world in one response (the folders rule): my stories with view counts,
     * then each visible peer's with my `viewed` flags, peers in most-recent-story order.
     * Bounded by construction — people you talk to × 24 hours — so no cursor exists to page
     * it.
     */
    public function index(Request $request): Response
    {
        $me = (int) $request->user()?->id;

        $mine = array_map(
            fn (object $row) => PostStory::wire($row, viewed: true, viewCount: (int) $row->view_count),
            DB::select(<<<'SQL'
                SELECT s.*, (SELECT count(*) FROM story_views v WHERE v.story_id = s.id) AS view_count
                  FROM stories s
                 WHERE s.user_id = :me AND s.expires_at > now()
                 ORDER BY s.created_at
            SQL, ['me' => $me]),
        );

        $visible = StoryAudience::visible('aud', 's.user_id');

        $rows = DB::select(<<<SQL
            SELECT s.*, u.username, u.display_name, u.avatar_url, u.deleted_at,
                   (v.story_id IS NOT NULL) AS viewed
              FROM stories s
              JOIN users u ON u.id = s.user_id
              LEFT JOIN story_views v ON v.story_id = s.id AND v.viewer_id = :me1
             WHERE s.user_id <> :me2
               AND s.expires_at > now()
               AND {$visible}
             ORDER BY s.user_id, s.created_at
        SQL, [
            'me1' => $me,
            'me2' => $me,
            'aud1' => $me,
            'aud2' => $me,
            'aud3' => $me,
        ]);

        // Grouped per poster, peers ordered by their NEWEST story so the strip reads
        // freshest-first; a peer's stories stay in post order inside.
        $byPoster = [];

        foreach ($rows as $row) {
            $posterId = (int) $row->user_id;
            $identity = Present::identity($row);
            $byPoster[$posterId] ??= [
                'user' => [
                    'id' => (string) $posterId,
                    'username' => $identity['username'],
                    'display_name' => $identity['display_name'],
                    'avatar_url' => $identity['avatar_url'],
                    ...(isset($identity['deleted']) ? ['deleted' => true] : []),
                ],
                'stories' => [],
                'newest' => '',
            ];
            $byPoster[$posterId]['stories'][] = PostStory::wire($row, viewed: (bool) $row->viewed);
            $byPoster[$posterId]['newest'] = max($byPoster[$posterId]['newest'], (string) $row->created_at);
        }

        usort($byPoster, static fn (array $a, array $b) => strcmp($b['newest'], $a['newest']));

        $peers = array_map(static function (array $entry): array {
            unset($entry['newest']);

            return $entry;
        }, array_values($byPoster));

        return response()->json(['mine' => $mine, 'peers' => $peers]);
    }

    public function file(Request $request, string $id): Response
    {
        $me = (int) $request->user()?->id;
        $row = $this->readable($me, $id);

        if ($row->storage_key === null) {
            throw ApiException::notFound();
        }

        $disk = Storage::disk((string) config('skein.media.disk'));
        $key = (string) $row->storage_key;

        if (! $disk->exists($key)) {
            throw ApiException::notFound();
        }

        return new StreamedResponse(function () use ($disk, $key): void {
            $stream = $disk->readStream($key);
            if ($stream !== false && $stream !== null) {
                fpassthru($stream);
                fclose($stream);
            }
        }, 200, [
            'Content-Type' => (string) $row->mime,
            'Content-Length' => (string) $disk->size($key),
            // Immutable for the story's LIFETIME, which its URL outlives by nothing: the row
            // is hard-deleted at expiry and the route 404s.
            'Cache-Control' => 'private, max-age=86400, immutable',
            'X-Content-Type-Options' => 'nosniff',
            'Vary' => 'Authorization',
        ]);
    }

    /** Idempotent by the PK; my own story folds into the same no-op a repeat does. */
    public function view(Request $request, string $id): Response
    {
        $me = (int) $request->user()?->id;
        $row = $this->readable($me, $id);

        if ((int) $row->user_id !== $me) {
            DB::insert(<<<'SQL'
                INSERT INTO story_views (story_id, viewer_id) VALUES (:sid, :me)
                ON CONFLICT (story_id, viewer_id) DO NOTHING
            SQL, ['sid' => (int) $row->id, 'me' => $me]);
        }

        return response()->noContent();
    }

    public function viewers(Request $request, string $id): Response
    {
        $me = (int) $request->user()?->id;
        $row = $this->owned($me, $id);

        $viewers = array_map(
            static function (object $v): array {
                $identity = Present::identity($v);

                return [
                    'user_id' => (string) $v->viewer_id,
                    'username' => $identity['username'],
                    'display_name' => $identity['display_name'],
                    'avatar_url' => $identity['avatar_url'],
                    'viewed_at' => Present::stamp($v->viewed_at),
                    ...(isset($identity['deleted']) ? ['deleted' => true] : []),
                ];
            },
            DB::select(<<<'SQL'
                SELECT v.viewer_id, v.viewed_at, u.username, u.display_name, u.avatar_url, u.deleted_at
                  FROM story_views v
                  JOIN users u ON u.id = v.viewer_id
                 WHERE v.story_id = :sid
                 ORDER BY v.viewed_at
            SQL, ['sid' => (int) $row->id]),
        );

        return response()->json(['viewers' => $viewers]);
    }

    /**
     * The poster's early delete: IMMEDIATE hard deletion — row first (views cascade), file
     * after, the sweep's own ordering, with the sweep's orphan pass as the net under a crash
     * between the two.
     */
    public function destroy(Request $request, string $id): Response
    {
        $me = (int) $request->user()?->id;
        $row = $this->owned($me, $id);

        DB::delete('DELETE FROM stories WHERE id = :id AND user_id = :me', ['id' => (int) $row->id, 'me' => $me]);

        if ($row->storage_key !== null) {
            Storage::disk((string) config('skein.media.disk'))->delete((string) $row->storage_key);
        }

        return response()->noContent();
    }

    /** A live story this requester may SEE: the poster's own, or one inside the audience. */
    private function readable(int $me, string $id): object
    {
        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        $visible = StoryAudience::visible('aud', 's.user_id');

        $row = DB::selectOne(<<<SQL
            SELECT s.* FROM stories s
             WHERE s.id = :sid
               AND s.expires_at > now()
               AND (s.user_id = :me0 OR {$visible})
        SQL, [
            'sid' => (int) $id,
            'me0' => $me,
            'aud1' => $me,
            'aud2' => $me,
            'aud3' => $me,
        ]);

        if ($row === null) {
            throw ApiException::notFound();
        }

        return $row;
    }

    /** A live story this requester POSTED; everything else is the same 404. */
    private function owned(int $me, string $id): object
    {
        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        $row = DB::selectOne(
            'SELECT * FROM stories WHERE id = :sid AND user_id = :me AND expires_at > now()',
            ['sid' => (int) $id, 'me' => $me],
        );

        if ($row === null) {
            throw ApiException::notFound();
        }

        return $row;
    }
}
