<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Conversations\AcceptConversation;
use App\Actions\Conversations\FindOrCreateDirectConversation;
use App\Actions\Conversations\SetArchived;
use App\Actions\Conversations\SetDisappearTimer;
use App\Actions\Conversations\SetDraft;
use App\Actions\Conversations\SetFolder;
use App\Actions\Conversations\SetMuted;
use App\Actions\Conversations\SetPinned;
use App\Actions\Sync\FetchConversationDelta;
use App\Exceptions\ApiException;
use App\Http\Controllers\Controller;
use App\Models\User;
use App\Support\BodyNormaliser;
use App\Support\ConversationGate;
use App\Support\ConversationSerialiser;
use App\Support\StrangerBudget;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;
use Illuminate\Support\Facades\DB;

class ConversationController extends Controller
{
    public function __construct(private readonly ConversationGate $gate) {}

    /**
     * GET /conversations?since=&limit= -- the metadata delta.
     *
     * An omitted `since` returns the full list, which is the first-run path. Nothing the
     * caller supplies can widen the scope: the query is driven by the authenticated user's own
     * participations and takes no other filter.
     */
    public function index(Request $request, FetchConversationDelta $delta): JsonResponse
    {
        $validated = $request->validate([
            'since' => ['nullable', 'date'],
            'limit' => ['nullable', 'integer', 'min:1'],
        ]);

        $payload = $delta->handle(
            (int) $request->user()?->id,
            $validated['since'] ?? null,
            (int) ($validated['limit'] ?? config('skein.conv_delta.limit_default')),
        );

        if ($request->user()?->owesConsent()) {
            $payload = ['policy_version' => (int) config('skein.consent_version')] + $payload;
        }

        return response()->json($payload);
    }

    /**
     * POST /conversations -- 200, never 201.
     *
     * The operation is find-or-create and idempotent, and a different status for the two cases
     * would tell the caller whether the conversation already existed -- which is exactly the
     * disclosure the access rules forbid everywhere else.
     */
    public function store(
        Request $request,
        FindOrCreateDirectConversation $dms,
        ConversationSerialiser $serialiser,
    ): JsonResponse {
        $validated = $request->validate([
            'type' => ['nullable', 'string', 'in:dm'],
            'peer_user_id' => ['required', 'integer', 'min:1'],
        ]);

        $me = (int) $request->user()?->id;
        $peer = (int) $validated['peer_user_id'];

        if ($peer !== $me && ! $this->dmExists($me, $peer)) {
            StrangerBudget::charge($me);

            // A provisional account is not addressable, and refusing it must not disclose that
            // it exists: same 404 as an id matching nothing.
            $exists = User::query()
                ->where('id', $peer)
                ->whereNotNull('username')
                ->whereNull('deleted_at')
                ->whereNotExists(fn ($q) => $q->from('blocks')
                    ->where(fn ($w) => $w->where('blocker_id', $me)->whereColumn('blocked_id', 'users.id'))
                    ->orWhere(fn ($w) => $w->whereColumn('blocker_id', 'users.id')->where('blocked_id', $me)))
                ->exists();

            if (! $exists) {
                throw ApiException::notFound();
            }
        }

        $conversation = $dms->handle($me, $peer);

        $payload = $serialiser->forUser($me, [(int) $conversation->id]);

        return response()->json([
            'conversation' => $payload['conversations'][0] ?? null,
            'users' => $payload['users'],
        ]);
    }

    private function dmExists(int $me, int $peer): bool
    {
        return DB::table('conversations')
            ->where('dm_lo_user_id', min($me, $peer))
            ->where('dm_hi_user_id', max($me, $peer))
            ->exists();
    }

    /** GET /conversations/{id}/participants -- the roster. */
    public function participants(Request $request, string $id, ConversationSerialiser $serialiser): JsonResponse
    {
        $me = (int) $request->user()?->id;
        $conversation = $this->gate->participation($me, $id);

        $rows = DB::select(<<<'SQL'
            SELECT user_id, role, joined_at
              FROM participants
             WHERE conversation_id = :cid AND left_at IS NULL
             ORDER BY user_id
        SQL, ['cid' => (int) $conversation->id]);

        return response()->json([
            'participants' => array_map(fn (object $row) => [
                'user_id' => (int) $row->user_id,
                'role' => $row->role,
                'joined_at' => ConversationSerialiser::stamp($row->joined_at),
            ], $rows),
            'users' => $serialiser->users(array_map(fn (object $row) => (int) $row->user_id, $rows)),
            'description' => $conversation->description,
        ]);
    }

    /**
     * POST /conversations/{id}/accept -- 204, idempotent.
     *
     * No body at all: the verb is the whole operation, exactly as `star()` and
     * `clearReaction()` are, so there is no payload a malformed request could turn into the
     * opposite intent. There is no `accepted: false` either -- un-accepting is blocking, which
     * is its own route.
     *
     * `ConversationGate::participation()` first, so accepting a conversation that is not yours
     * and accepting one that does not exist are the same 404.
     */
    public function accept(Request $request, string $id, AcceptConversation $action): Response
    {
        $conversation = $this->gate->participation((int) $request->user()?->id, $id);

        $action->handle((int) $conversation->id, (int) $request->user()?->id);

        return response()->noContent();
    }

    public function setPinned(Request $request, string $id, SetPinned $action): Response
    {
        $validated = $request->validate(['pinned' => ['required', 'boolean']]);

        $conversation = $this->gate->participation((int) $request->user()?->id, $id);

        $action->handle((int) $conversation->id, (int) $request->user()?->id, (bool) $validated['pinned']);

        return response()->noContent();
    }

    public function setMuted(Request $request, string $id, SetMuted $action): Response
    {
        $validated = $request->validate(['muted_until' => ['present', 'nullable', 'date']]);

        $conversation = $this->gate->participation((int) $request->user()?->id, $id);

        $action->handle((int) $conversation->id, (int) $request->user()?->id, $validated['muted_until'] ?? null);

        return response()->noContent();
    }

    /**
     * PUT /conversations/{id}/disappear -- `{"seconds": 86400|null}`.
     *
     * `present|nullable` for `/muted`'s reason: clearing the timer is the key with null, never
     * a lost key. The enum lives in the action; authorisation (participation, and the
     * group-admin gate) lives there too, folded into 404 -- so no `$this->gate` call here,
     * unlike `/muted`, whose action writes a per-user row and needs the conversation
     * pre-resolved.
     */
    public function setDisappearTimer(Request $request, string $id, SetDisappearTimer $action): Response
    {
        $validated = $request->validate(['seconds' => ['present', 'nullable', 'integer']]);

        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        $action->handle((int) $id, (int) $request->user()?->id, $validated['seconds'] ?? null);

        return response()->noContent();
    }

    /**
     * PUT /conversations/{id}/folder -- `{"folder_id": 7|null}`.
     *
     * `present|nullable|integer|min:1`: `present` so that clearing is expressed by sending the
     * key with null rather than by omitting it, which is the same rule `/muted` applies to
     * `muted_until` and for the same reason -- a destructive operation must not be the failure
     * mode of a payload that lost a key.
     */
    public function setFolder(Request $request, string $id, SetFolder $action): Response
    {
        $validated = $request->validate(['folder_id' => ['present', 'nullable', 'integer', 'min:1']]);

        $conversation = $this->gate->participation((int) $request->user()?->id, $id);

        $action->handle(
            (int) $conversation->id,
            (int) $request->user()?->id,
            $validated['folder_id'] === null ? null : (int) $validated['folder_id'],
        );

        return response()->noContent();
    }

    /**
     * PUT /conversations/{id}/archived -- `{"archived": true|false}`.
     *
     * A boolean, not a timestamp, and the asymmetry with `/muted` is deliberate. The instant is
     * the server's own record of when the user archived, so a client supplying it would be
     * supplying a clock the server cannot trust. `muted_until` takes a client timestamp because
     * the user picks the duration: one field carries a user's choice, the other carries a
     * server's observation.
     */
    public function setArchived(Request $request, string $id, SetArchived $action): Response
    {
        $validated = $request->validate(['archived' => ['present', 'boolean']]);

        $conversation = $this->gate->participation((int) $request->user()?->id, $id);

        $action->handle((int) $conversation->id, (int) $request->user()?->id, (bool) $validated['archived']);

        return response()->noContent();
    }

    /**
     * PUT /conversations/{id}/draft -- `{"draft": "half a sentence"|null, "updated_at":
     * "2026-09-04T09:30:15.250Z"}`.
     */
    public function setDraft(Request $request, string $id, SetDraft $action): JsonResponse
    {
        $validated = $request->validate([
            'draft' => ['present', 'nullable', 'string'],
            'updated_at' => ['required', 'date'],
        ]);

        $conversation = $this->gate->participation((int) $request->user()?->id, $id);

        $stored = $action->handle(
            (int) $conversation->id,
            (int) $request->user()?->id,
            BodyNormaliser::caption($validated['draft']),
            (string) $validated['updated_at'],
        );

        return response()->json(['stored' => $stored]);
    }
}
