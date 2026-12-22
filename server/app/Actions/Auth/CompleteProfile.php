<?php

declare(strict_types=1);

namespace App\Actions\Auth;

use App\Actions\Conversations\EnsureSavedMessages;
use App\Exceptions\ApiException;
use App\Models\User;
use App\Support\ErrorCode;
use App\Support\Usernames;
use Illuminate\Database\UniqueConstraintViolationException;
use Illuminate\Support\Facades\DB;

/**
 * The single write that ends the provisional state.
 *
 * Both fields are validated before either is persisted -- shape by the form request, the
 * reserved list here -- so a request that fails on the username leaves the account entirely
 * unchanged and can be retried with the same display name.
 */
final class CompleteProfile
{
    public function __construct(private readonly EnsureSavedMessages $savedMessages) {}

    /**
     * @throws ApiException 422 username_reserved, 409 username_taken,
     *                      409 profile_already_complete
     */
    public function handle(User $user, string $username, string $displayName): User
    {
        if (Usernames::isReserved($username)) {
            throw ApiException::of(ErrorCode::UsernameReserved);
        }

        try {
            return DB::transaction(function () use ($user, $username, $displayName): User {
                // Guarded on `username IS NULL`, so "callable exactly once per account" holds
                // against two concurrent requests on the same credential rather than only
                // against a sequential retry.
                $updated = DB::selectOne(<<<'SQL'
                    UPDATE users
                       SET username = :username, display_name = :display_name, updated_at = now()
                     WHERE id = :id AND username IS NULL
                    RETURNING id
                SQL, [
                    'username' => $username,
                    'display_name' => $displayName,
                    'id' => $user->id,
                ]);

                if ($updated === null) {
                    throw ApiException::of(ErrorCode::ProfileAlreadyComplete);
                }

                $this->savedMessages->handle((int) $user->id);

                return User::query()->findOrFail($user->id);
            });
        } catch (UniqueConstraintViolationException) {
            throw ApiException::of(ErrorCode::UsernameTaken);
        }
    }
}
