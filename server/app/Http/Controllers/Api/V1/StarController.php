<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Messaging\ListStarred;
use App\Actions\Messaging\StarMessage;
use App\Exceptions\ApiException;
use App\Http\Controllers\Controller;
use App\Support\MessageSerialiser;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;

/**
 * Stars: two writes and one read.
 *
 * ```
 * PUT    /messages/{id}/star   -> 204
 * DELETE /messages/{id}/star   -> 204
 * GET    /starred?cursor&limit -> 200 {results: [{cid, message}, …], next_cursor, has_more}
 *
 * ```
 */
class StarController extends Controller
{
    /** PUT /messages/{id}/star -- set, idempotent. */
    public function store(Request $request, string $id, StarMessage $stars): Response
    {
        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        $stars->star((int) $id, (int) $request->user()?->id);

        return response()->noContent();
    }

    /**
     * DELETE /messages/{id}/star -- clear, idempotent, and it cannot fail.
     *
     * 204 for a message that was never starred and for one that does not exist alike: the
     * caller asked for an end state and holds it afterwards. A non-numeric id is still
     * refused, so the route's parameter contract is the same on both verbs.
     */
    public function destroy(Request $request, string $id, StarMessage $stars): Response
    {
        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        $stars->unstar((int) $id, (int) $request->user()?->id);

        return response()->noContent();
    }

    /**
     * GET /starred -- the caller's own starred messages, newest first.
     *
     * `limit` is validated only as an integer and its bound is applied by CLAMPING, never by
     * refusing -- `/search`'s rule and `SyncRequest`'s, for their reason: a client that asks
     * for more than the ceiling can do nothing useful with an error.
     *
     * It reads `skein.search.page_size` / `limit_max`, and that is deliberate rather than a
     * copy-paste.
     */
    public function index(Request $request, ListStarred $starred): JsonResponse
    {
        $request->validate([
            'cursor' => ['nullable', 'integer'],
            'limit' => ['nullable', 'integer'],
        ]);

        $limit = (int) $request->query('limit', (string) config('skein.search.page_size'));
        $limit = max(1, min($limit, (int) config('skein.search.limit_max')));

        $cursor = $request->query('cursor');

        $rows = $starred->handle(
            userId: (int) $request->user()?->id,
            cursor: $cursor === null || $cursor === '' ? null : (int) $cursor,
            limit: $limit,
        );

        $messages = MessageSerialiser::rows($rows);

        $results = [];

        foreach ($rows as $index => $row) {
            $results[] = [
                'cid' => (string) $row->conversation_id,
                'message' => $messages[$index],
            ];
        }

        return response()->json([
            'results' => $results,
            'next_cursor' => $rows === [] ? null : (string) $rows[count($rows) - 1]->id,
            'has_more' => count($rows) === $limit,
        ]);
    }
}
