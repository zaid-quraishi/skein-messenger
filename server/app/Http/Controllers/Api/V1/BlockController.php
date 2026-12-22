<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Users\BlockUser;
use App\Actions\Users\UnblockUser;
use App\Http\Controllers\Controller;
use App\Support\ConversationSerialiser;
use App\Support\StrangerBudget;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;
use Illuminate\Support\Facades\DB;

/** Blocking's three routes. */
class BlockController extends Controller
{
    public function __construct(private readonly ConversationSerialiser $serialiser) {}

    /**
     * GET /blocks -> 200 {blocks: [{user_id, created_at}], users: [{…}]}
     *
     * `blocker_id = :me` is IN the statement and is the only thing that selects rows -- no
     * parameter a caller supplies can widen it, which is the property `ConversationGate` states
     * for conversations applied to a second table.
     */
    public function index(Request $request): JsonResponse
    {
        $rows = DB::select(<<<'SQL'
            SELECT blocked_id, created_at
              FROM blocks
             WHERE blocker_id = :me
             ORDER BY blocked_id
        SQL, ['me' => (int) $request->user()?->id]);

        return response()->json([
            'blocks' => array_map(fn (object $row) => [
                'user_id' => (int) $row->blocked_id,
                'created_at' => ConversationSerialiser::stamp($row->created_at),
            ], $rows),
            'users' => $this->serialiser->users(array_map(fn (object $row) => (int) $row->blocked_id, $rows)),
        ]);
    }

    /**
     * PUT /blocks/{userId} -> 204
     *
     * 204 for a block that was already set, for a self-block and for an id naming nobody alike.
     * The three are one answer because the action is one statement whose `WHERE` makes each of
     * them zero rows -- see `BlockUser`, which carries the argument for why "no such user" is
     * silence rather than a 404 and why the self case is a predicate rather than a caught
     * constraint violation.
     */
    public function store(Request $request, string $userId, BlockUser $action): Response
    {
        $me = (int) $request->user()?->id;
        $target = (int) $userId;

        // `GET /blocks` returns the profile of everyone blocked, so blocking by bare id
        // is a way to list users. Repeating a block already made discloses nothing.
        if (! DB::table('blocks')->where('blocker_id', $me)->where('blocked_id', $target)->exists()) {
            StrangerBudget::chargeUnlessKnown($me, $target);
        }

        $action->handle($me, $target);

        return response()->noContent();
    }

    /**
     * DELETE /blocks/{userId} -> 204
     *
     * 204 whether or not there was a row, because the caller asked for an end state and that
     * is the end state. See `UnblockUser`.
     */
    public function destroy(Request $request, string $userId, UnblockUser $action): Response
    {
        $action->handle((int) $request->user()?->id, (int) $userId);

        return response()->noContent();
    }
}
