<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Search\SearchMessages;
use App\Exceptions\ApiException;
use App\Http\Controllers\Controller;
use App\Support\MessageSerialiser;
use App\Support\SearchTerms;
use Carbon\CarbonImmutable;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;

/** `GET /api/v1/search` -- full-text search over the caller's conversations. */
class SearchController extends Controller
{
    public function __invoke(Request $request, SearchMessages $search): JsonResponse
    {
        /* `before` / `after` are INSTANTS, not calendar days. */
        $request->validate([
            'text' => ['required', 'string'],
            'conversation_id' => ['nullable', 'integer'],
            'from_user_id' => ['nullable', 'integer'],
            'before' => ['nullable', 'date'],
            'after' => ['nullable', 'date'],
            'has_link' => ['nullable', 'boolean'],
            'cursor' => ['nullable', 'integer'],
            'limit' => ['nullable', 'integer'],
        ]);

        $tokens = SearchTerms::tokens((string) $request->query('text'));

        /*
         * An operator-only query (`in:work has:link`) carries no FTS predicate, so it is a
         * sequential scan of every message in every conversation the caller participates in,
         * ordered by the primary key -- the one shape of this query that can hurt a production
         * database.
         *
         * `has_link` is a `~*` recheck with no index and it can have none, so it is bounded
         * only because it can only ever run on rows the GIN bitmap already produced. Remove
         * this refusal and it becomes a full scan of a user's entire corpus.
         */
        if ($tokens === []) {
            throw ApiException::validation(['text' => ['required']]);
        }

        $limit = (int) $request->query('limit', (string) config('skein.search.page_size'));
        $limit = max(1, min($limit, (int) config('skein.search.limit_max')));

        /*
         * A `conversation_id` the caller is not in, and an unknown `from_user_id`, are 200 with
         * an empty result set -- never a 404. A 404 would make this endpoint a membership
         * oracle over every conversation id on the server and a user-existence oracle over
         * every account, both reachable by any authenticated caller and both far cheaper to
         * walk than `/users?username=`, which has its own limiter for exactly this reason.
         */
        $rows = $search->handle(
            userId: (int) $request->user()?->id,
            tsQuery: SearchTerms::toTsQuery($tokens),
            conversationId: $this->intOrNull($request->query('conversation_id')),
            fromUserId: $this->intOrNull($request->query('from_user_id')),
            after: $this->instantOrNull($request->query('after')),
            before: $this->instantOrNull($request->query('before')),
            hasLink: $request->boolean('has_link'),
            cursor: $this->intOrNull($request->query('cursor')),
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

        /*
         * `has_more` from the page being full, and `next_cursor` from the last row's id -- no
         * `limit + 1`. The cursor is a row id the client already holds: one integer, opaque,
         * monotone, and immune to the "two rows share a timestamp" bug a `(created_at, id)`
         * cursor invites on a wire whose timestamps are millisecond-truncated.
         */
        return response()->json([
            'results' => $results,
            'next_cursor' => $rows === [] ? null : (string) $rows[count($rows) - 1]->id,
            'has_more' => count($rows) === $limit,
        ]);
    }

    private function intOrNull(mixed $value): ?int
    {
        return $value === null || $value === '' ? null : (int) $value;
    }

    /**
     * Normalised to the one timestamp shape this wire uses (`Present::stamp`'s), so the value
     * bound into `CAST(… AS timestamptz)` is unambiguous whatever legal instant spelling the
     * client sent.
     */
    private function instantOrNull(mixed $value): ?string
    {
        return $value === null || $value === ''
            ? null
            : CarbonImmutable::parse((string) $value)->toIso8601ZuluString('millisecond');
    }
}
