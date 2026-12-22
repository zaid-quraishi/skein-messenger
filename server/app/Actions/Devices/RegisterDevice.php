<?php

declare(strict_types=1);

namespace App\Actions\Devices;

use App\Models\Device;
use App\Models\User;
use Illuminate\Support\Facades\DB;

/**
 * Called inside verification, once the code has been consumed.
 *
 * Creates or resumes the account for the normalised address -- never a duplicate:
 * `users_email_unique` plus the `ON CONFLICT DO NOTHING` probe means two concurrent first
 * verifications converge on one row, and a provisional account is returned as-is rather than
 * replaced, which is what makes a half-finished signup resumable.
 *
 * The bearer credential is minted here and returned exactly once.
 */
final class RegisterDevice
{
    public function __construct(
        private readonly CreateDeviceRecord $records,
        private readonly IssueDeviceToken $tokens,
    ) {}

    /**
     * @param  array{name?: string|null, platform: string, push_token?: string|null}  $descriptor
     * @return array{user: User, device: Device, token: string}
     */
    public function handle(string $normalisedEmail, array $descriptor): array
    {
        return DB::transaction(function () use ($normalisedEmail, $descriptor): array {
            $user = $this->findOrCreateUser($normalisedEmail);

            $device = $this->records->handle($user, $descriptor);

            $token = $this->tokens->handle($user, $device);

            return ['user' => $user, 'device' => $device, 'token' => $token];
        });
    }

    /**
     * `FOR SHARE` and the retry. The plain `WHERE email = :email` this replaced was a snapshot
     * read: under READ COMMITTED it sees the row exactly as it stood before `DeleteAccount`'s
     * `FOR UPDATE` transaction commits, `deleted_at` and all -- so a device created in a race
     * with a deletion would resolve to the (still, for a few more statements) live-looking row,
     * and mint a working token for an account that is about to be a tombstone. `FOR SHARE`
     * instead BLOCKS on `DeleteAccount`'s row lock: this cannot return until that transaction
     * commits or rolls back, so it never reads the half-finished middle.
     */
    private function findOrCreateUser(string $normalisedEmail): User
    {
        $inserted = DB::selectOne(
            'INSERT INTO users (email) VALUES (:email)
             ON CONFLICT (email) DO NOTHING
             RETURNING id',
            ['email' => $normalisedEmail],
        );

        if ($inserted !== null) {
            return User::query()->findOrFail($inserted->id);
        }

        // The peer won the race, or the account already existed -- either a live account (the
        // common case, returned unmodified) or one that `DeleteAccount` holds `FOR UPDATE`, in
        // which case this waits for that transaction to conclude before reading anything.
        $existing = DB::selectOne(
            'SELECT id FROM users WHERE email = :email AND deleted_at IS NULL FOR SHARE',
            ['email' => $normalisedEmail],
        );

        if ($existing !== null) {
            return User::query()->findOrFail($existing->id);
        }

        // Nothing matched AFTER waiting on the lock: the deletion that held it committed while
        // this waited, freeing the email (`nullIdentity()` nulls it in the same transaction).
        // One retry -- nothing else can be holding this email any more.
        $retried = DB::selectOne(
            'INSERT INTO users (email) VALUES (:email) RETURNING id',
            ['email' => $normalisedEmail],
        );

        return User::query()->findOrFail($retried->id);
    }
}
