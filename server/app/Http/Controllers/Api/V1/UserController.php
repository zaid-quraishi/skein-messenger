<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Users\DeleteAccount;
use App\Actions\Users\UpdateDisplayName;
use App\Exceptions\ApiException;
use App\Http\Controllers\Controller;
use App\Models\User;
use App\Support\ConversationSerialiser;
use App\Support\Present;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;
use Illuminate\Support\Facades\DB;

/** The two user reads, forced by add-by-username. */
class UserController extends Controller
{
    public function __construct(private readonly ConversationSerialiser $serialiser) {}

    /**
     * GET /users?username=asha -> 200 {user} | 404 GET /users?ids=7,42,55 -> 200 {users}
     *
     * Exactly one of the two, because they answer different questions and returning both from
     * one call would mean a response shape that depends on which parameters happened to be
     * supplied.
     */
    public function index(Request $request): JsonResponse
    {
        $request->validate([
            'username' => ['required_without:ids', 'prohibits:ids', 'string'],
            // Format only. The 100 cap is enforced below against the parsed list, so "101 ids"
            // and "101 ids of which 40 are duplicates" are not two different answers.
            'ids' => ['required_without:username', 'string', 'regex:/^\d+(,\d+)*$/'],
        ]);

        return $request->has('username')
            ? response()->json(['user' => $this->byUsername((string) $request->query('username'))])
            : response()->json(['users' => $this->byIds((int) $request->user()?->id, (string) $request->query('ids'))]);
    }

    /** PATCH /me/profile -> 200 {user} */
    public function updateProfile(Request $request, UpdateDisplayName $update): JsonResponse
    {
        $request->validate([
            'display_name' => ['string'],
            'about' => ['nullable', 'string'],
        ]);

        /** @var User $user */
        $user = $request->user();

        return response()->json([
            'user' => Present::user($update->handle($user, $request->only(['display_name', 'about']))),
        ]);
    }

    /**
     * `DELETE /users/me` -> 204.
     *
     * The whole action -- device revocation, leaving every group, the tombstone write, the
     * confirmation check -- is {@see DeleteAccount}; this method is only the wire adapter.
     */
    public function destroy(Request $request, DeleteAccount $delete): Response
    {
        /** @var User $user */
        $user = $request->user();

        $delete->handle($user, $request->input('confirm'));

        return response()->noContent();
    }

    /**
     * Exact match, case-insensitive through the `citext` column and its partial unique index --
     * no prefix search, no substring match, no listing.
     *
     * @return array<string, mixed>
     */
    private function byUsername(string $username): array
    {
        $id = User::query()
            ->where('username', mb_strtolower(trim($username), 'UTF-8'))
            ->whereNotNull('username')
            ->whereNull('deleted_at')
            ->value('id');

        if ($id === null) {
            throw ApiException::notFound();
        }

        return $this->serialiser->users([(int) $id])[0];
    }

    /**
     * Scoped to users who share at least one conversation with the requester.
     *
     * The requester's own participation must be current (`mine.left_at IS NULL`)
     *
     * Target's must not be, deliberately: a departed member of a shared group is precisely the
     * case this endpoint exists for, and filtering them would make it useless for the only job
     * it has.
     *
     * @return list<array<string, mixed>>
     */
    private function byIds(int $userId, string $raw): array
    {
        $ids = array_values(array_unique(array_map('intval', explode(',', $raw))));

        if (count($ids) > 100) {
            throw ApiException::validation(['ids' => ['too_many']]);
        }

        $rows = DB::select(<<<'SQL'
            SELECT DISTINCT theirs.user_id
              FROM participants mine
              JOIN participants theirs ON theirs.conversation_id = mine.conversation_id
              JOIN users u ON u.id = theirs.user_id AND u.username IS NOT NULL
             WHERE mine.user_id = :me AND mine.left_at IS NULL
               AND theirs.user_id = ANY(CAST(:ids AS bigint[]))
        SQL, ['me' => $userId, 'ids' => '{'.implode(',', $ids).'}']);

        // An id the requester shares nothing with is simply absent.
        return $this->serialiser->users(array_map(fn (object $row) => (int) $row->user_id, $rows));
    }
}
