<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Users\ReadPresence;
use App\Actions\Users\SetPresenceVisibility;
use App\Http\Controllers\Controller;
use App\Models\User;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Validation\Rule;

/**
 * Presence's three routes.
 *
 * One read about somebody else, and a private setting about yourself.
 */
class PresenceController extends Controller
{
    /**
     * GET /users/{id}/presence -> 200 {presence}
     *
     * `(int)` on a non-numeric segment yields 0, which names no user and is therefore already
     * the "no such user" case -- the same answer by the same statement rather than a second
     * refusal shape for a malformed id, which is the rule `BlockController::store` already
     * applies to its own segment.
     */
    public function show(Request $request, string $id, ReadPresence $action): JsonResponse
    {
        return response()->json([
            'presence' => $action->handle((int) $request->user()?->id, (int) $id),
        ]);
    }

    /**
     * GET /me/presence-visibility -> 200 {visibility}
     *
     * Answers the caller's OWN setting and there is no route on which another user's could be
     * named -- `/me` is what makes "only your own" structural rather than checked, exactly as
     * `/me/profile` and `/me/avatar` already are. A route that answered somebody else's would
     * be the disclosure the setting exists to prevent: a value stating that a user hides their
     * presence tells you they hide it.
     */
    public function visibility(Request $request): JsonResponse
    {
        /** @var User $user */
        $user = $request->user();

        return response()->json(['visibility' => $user->presence_visibility]);
    }

    /**
     * PUT /me/presence-visibility -> 200 {visibility}
     *
     * The per-field setting shape `/conversations/{id}/pinned`, `/muted`, `/archived` and
     * `/folder` already establish: one route, one field, an idempotent verb, and a write that
     * lands on the acting user's own row.
     */
    public function setVisibility(Request $request, SetPresenceVisibility $action): JsonResponse
    {
        $request->validate([
            'visibility' => ['required', 'string', Rule::in(SetPresenceVisibility::VALUES)],
        ]);

        return response()->json([
            'visibility' => $action->handle(
                (int) $request->user()?->id,
                (string) $request->input('visibility'),
            ),
        ]);
    }
}
