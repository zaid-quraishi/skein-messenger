<?php

declare(strict_types=1);

namespace App\Actions\Auth;

use App\Exceptions\ApiException;
use App\Support\ErrorCode;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Hash;

/**
 * Arm, disarm, and report the two-step PIN.
 *
 * Every verb here is an AUTHENTICATED user acting on their own row, and none demands the
 * current PIN first: an unlocked signed-in phone can disarm the PIN whatever ceremony we add,
 * so a current-PIN prompt would be theatre -- the PIN's one job is gating new devices at the
 * email-code door, which `VerifyAuthCode::requirePin` owns. There is deliberately NO recovery
 * path: a reset through the email channel would reduce the second factor to the first, so v1's
 * PIN is exactly as strong as remembering it.
 */
final class ManagePin
{
    public function armed(int $userId): bool
    {
        return (bool) DB::scalar('SELECT pin_hash IS NOT NULL FROM users WHERE id = ?', [$userId]);
    }

    public function arm(int $userId, mixed $pin): void
    {
        if (! is_string($pin) || preg_match('/^[0-9]{6}$/', $pin) !== 1) {
            throw ApiException::validation(['pin' => ['invalid']]);
        }

        // `AND deleted_at IS NULL` -- see `UploadAvatar::set()`'s identical guard for why.
        $affected = DB::update(<<<'SQL'
            UPDATE users
               SET pin_hash          = :hash,
                   pin_attempts_left = :reset,
                   pin_locked_until  = NULL
             WHERE id = :id AND deleted_at IS NULL
        SQL, [
            'hash' => Hash::make($pin),
            'reset' => (int) config('skein.auth.max_attempts'),
            'id' => $userId,
        ]);

        if ($affected === 0) {
            throw ApiException::of(ErrorCode::Unauthenticated);
        }
    }

    public function disarm(int $userId): void
    {
        $affected = DB::update(<<<'SQL'
            UPDATE users
               SET pin_hash          = NULL,
                   pin_attempts_left = :reset,
                   pin_locked_until  = NULL
             WHERE id = :id AND deleted_at IS NULL
        SQL, ['reset' => (int) config('skein.auth.max_attempts'), 'id' => $userId]);

        if ($affected === 0) {
            throw ApiException::of(ErrorCode::Unauthenticated);
        }
    }
}
