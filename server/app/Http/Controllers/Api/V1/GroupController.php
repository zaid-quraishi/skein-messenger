<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Conversations\AddMember;
use App\Actions\Conversations\CreateGroup;
use App\Actions\Conversations\GroupInviteCode;
use App\Actions\Conversations\JoinByInvite;
use App\Actions\Conversations\LeaveGroup;
use App\Actions\Conversations\RemoveMember;
use App\Actions\Conversations\SetGroupAvatar;
use App\Actions\Conversations\SetGroupDescription;
use App\Actions\Conversations\SetGroupPermission;
use App\Actions\Conversations\SetGroupTitle;
use App\Actions\Conversations\SetParticipantRole;
use App\Actions\Users\UploadAvatar;
use App\Exceptions\ApiException;
use App\Http\Controllers\Controller;
use App\Support\ConversationGate;
use App\Support\ConversationSerialiser;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;
use Illuminate\Support\Facades\DB;

/**
 * Groups.
 *
 * Every route here goes through `ConversationGate::group()` before its action -- except
 * creation, which has no conversation to gate. The gate answers "may you see this conversation
 * at all", and for the admin-only routes "does your role plausibly permit this"; the guarded
 * `WHERE` inside `MembershipTransaction` is the decision. See that class for why the two are
 * not redundant.
 */
class GroupController extends Controller
{
    public function __construct(
        private readonly ConversationGate $gate,
        private readonly ConversationSerialiser $serialiser,
    ) {}

    /**
     * POST /conversations/groups -- 201, always.
     *
     * A separate route rather than `type: "group"` on `POST /conversations`. That endpoint is
     * find-or-create, idempotent and documented as always 200, precisely so a caller cannot
     * learn whether the conversation already existed.
     */
    public function store(Request $request, CreateGroup $action): JsonResponse
    {
        $validated = $request->validate([
            // `title` is deliberately absent: `GroupTitle` owns every title rule and reports
            // them as stable field tokens rather than English.
            'avatar_url' => ['nullable', 'string'],
            'creation_key' => ['required', 'string', 'max:64', 'regex:/^[\x21-\x7E]+$/'],
            // An abuse bound, not the cap. It sits above 500 so a request naming 500 members
            // still reaches the `group_full` rejection that names the limit, rather than being
            // refused for its length.
            'usernames' => ['array', 'max:1000'],
            'usernames.*' => ['string'],
        ]);

        $me = (int) $request->user()?->id;

        $result = $action->handle(
            $me,
            $request->input('title'),
            SetGroupAvatar::validate($validated['avatar_url'] ?? null),
            array_values($validated['usernames'] ?? []),
            $validated['creation_key'],
        );

        return response()->json($this->payload($me, $result['id'], $result['user_ids']), 201);
    }

    /**
     * POST /conversations/{id}/participants -- 200 with the updated roster.
     *
     * The only membership route that answers with a body: the caller has just changed who is
     * in the group and needs the new roster to render it, and a second request for it would
     * race the change it just made.
     */
    public function addParticipant(Request $request, string $id, AddMember $action): JsonResponse
    {
        $validated = $request->validate(['username' => ['required', 'string']]);

        $me = (int) $request->user()?->id;
        $conversation = $this->gate->group($me, $id);

        $action->handle((int) $conversation->id, $me, $validated['username']);

        return response()->json($this->payload($me, (int) $conversation->id, $this->roster((int) $conversation->id)));
    }

    public function removeParticipant(Request $request, string $id, string $userId, RemoveMember $action): Response
    {
        $me = (int) $request->user()?->id;
        $conversation = $this->gate->group($me, $id, requireAdmin: true);

        $action->handle((int) $conversation->id, $me, $this->userId($userId));

        return response()->noContent();
    }

    /**
     * DELETE /conversations/{id}/participants/me.
     *
     * `me` rather than the caller's own id, mirroring `PUT /devices/me/push-token` -- and a
     * separate route from removal because the two have different authorisation, different
     * succession behaviour and different system messages.
     */
    public function leave(Request $request, string $id, LeaveGroup $action): Response
    {
        $me = (int) $request->user()?->id;
        $conversation = $this->gate->group($me, $id);

        $action->handle((int) $conversation->id, $me);

        return response()->noContent();
    }

    /**
     * PUT /conversations/{id}/participants/{userId}/role.
     *
     * A `PUT` on a sub-resource, not `/promote` + `/demote`: one route, one handler, one body
     * field, and demote is the same code path as promote.
     */
    public function setRole(Request $request, string $id, string $userId, SetParticipantRole $action): Response
    {
        $validated = $request->validate(['role' => ['required', 'string']]);

        $me = (int) $request->user()?->id;
        $conversation = $this->gate->group($me, $id, requireAdmin: true);

        $action->handle((int) $conversation->id, $me, $this->userId($userId), $validated['role']);

        return response()->noContent();
    }

    public function setTitle(Request $request, string $id, SetGroupTitle $action): Response
    {
        $me = (int) $request->user()?->id;
        $conversation = $this->gate->group($me, $id, requireEditInfo: true);

        $action->handle((int) $conversation->id, $me, $request->input('title'));

        return response()->noContent();
    }

    public function setAvatar(Request $request, string $id, SetGroupAvatar $action): Response
    {
        $request->validate(['avatar_url' => ['present', 'nullable', 'string']]);

        $me = (int) $request->user()?->id;
        $conversation = $this->gate->group($me, $id, requireEditInfo: true);

        $action->handle((int) $conversation->id, $me, $request->input('avatar_url'));

        return response()->noContent();
    }

    /**
     * PUT /conversations/{id}/description -- `{"description": string|null}`. Empty and null
     * both clear; the permission is the title's.
     */
    public function setDescription(Request $request, string $id, SetGroupDescription $action): Response
    {
        $me = (int) $request->user()?->id;
        $conversation = $this->gate->group($me, $id, requireEditInfo: true);

        $action->handle((int) $conversation->id, $me, $request->input('description'));

        return response()->noContent();
    }

    /**
     * PUT /conversations/{id}/permissions -- `{"setting": ..., "value": bool}`. One setting per
     * call, admin only, whatever `members_can_edit_info` says: members may not govern what
     * members may do.
     */
    public function setPermission(Request $request, string $id, SetGroupPermission $action): Response
    {
        $me = (int) $request->user()?->id;
        $conversation = $this->gate->group($me, $id, requireAdmin: true);

        $action->handle((int) $conversation->id, $me, $request->input('setting'), $request->input('value'));

        return response()->noContent();
    }

    /**
     * The invite code's three admin verbs. GET reads, PUT mints fresh -- "create" and "reset"
     * are one verb so a leaked code dies the moment an admin acts -- and DELETE revokes,
     * idempotently. None of the three mints a system message or advances the conversation.
     */
    public function invite(Request $request, string $id, GroupInviteCode $action): JsonResponse
    {
        $me = (int) $request->user()?->id;
        $conversation = $this->gate->group($me, $id, requireAdmin: true);

        return response()->json(['code' => $action->read((int) $conversation->id, $me)]);
    }

    public function resetInvite(Request $request, string $id, GroupInviteCode $action): JsonResponse
    {
        $me = (int) $request->user()?->id;
        $conversation = $this->gate->group($me, $id, requireAdmin: true);

        return response()->json(['code' => $action->mint((int) $conversation->id, $me)]);
    }

    public function revokeInvite(Request $request, string $id, GroupInviteCode $action): Response
    {
        $me = (int) $request->user()?->id;
        $conversation = $this->gate->group($me, $id, requireAdmin: true);

        $action->revoke((int) $conversation->id, $me);

        return response()->noContent();
    }

    public function previewInvite(Request $request, string $code, JoinByInvite $action): JsonResponse
    {
        return response()->json($action->preview($code));
    }

    /**
     * POST /invites/{code} -- join, or no-op for a current member; either way the response
     * names the conversation so the client can open it.
     */
    public function joinInvite(Request $request, string $code, JoinByInvite $action): JsonResponse
    {
        $conversationId = $action->join($code, (int) $request->user()?->id);

        return response()->json($this->payload((int) $request->user()?->id, $conversationId, $this->roster($conversationId)));
    }

    /** POST /conversations/{id}/avatar -- multipart, one `file` part. */
    public function uploadAvatar(Request $request, string $id, UploadAvatar $upload, SetGroupAvatar $action): Response
    {
        $me = (int) $request->user()?->id;

        // Authorise, THEN process. Written as two statements rather than folded into one call
        // so the order is a thing a reader can see rather than a consequence of PHP's argument
        // evaluation.
        $conversation = $this->gate->group($me, $id, requireEditInfo: true);

        $avatarUrl = $upload->store($request->file('file'));

        $action->handle((int) $conversation->id, $me, $avatarUrl);

        return response()->noContent();
    }

    /**
     * The conversation plus the profiles of everyone it names.
     *
     * `users` is built from the roster explicitly rather than from whatever the serialiser's
     * participant list happens to contain, because a group's serialised participant list
     * carries only the requester's own row -- so a client would otherwise be handed a member
     * list it cannot put names to.
     *
     * @param  list<int>  $userIds
     * @return array{conversation: array<string, mixed>|null, users: list<array<string, mixed>>}
     */
    private function payload(int $me, int $conversationId, array $userIds): array
    {
        $conversation = $this->serialiser->forUser($me, [$conversationId], allUsers: false)['conversations'][0] ?? null;

        return [
            'conversation' => $conversation,
            'users' => $conversation === null ? [] : $this->serialiser->users($userIds),
        ];
    }

    /** @return list<int> */
    private function roster(int $conversationId): array
    {
        return array_map(fn (object $row) => (int) $row->user_id, DB::select(
            'SELECT user_id FROM participants WHERE conversation_id = ? AND left_at IS NULL ORDER BY user_id',
            [$conversationId],
        ));
    }

    /**
     * A path segment is a string. A non-numeric one names no user, and must fail as a
     * validation error rather than as a silent cast to 0 that would then match nothing and
     * report success.
     */
    private function userId(string $value): int
    {
        if (! ctype_digit($value) || (int) $value <= 0) {
            throw ApiException::validation(['user_id' => ['invalid']]);
        }

        return (int) $value;
    }
}
