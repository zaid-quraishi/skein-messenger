<?php

declare(strict_types=1);

namespace App\Actions\Auth;

use App\Exceptions\ApiException;
use App\Support\ErrorCode;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Hash;

/**
 * Consumes a verification code, or explains why it could not.
 *
 * The shape is: one unlocked classifying SELECT, then one atomic compare-and-swap. The SELECT
 * exists only to choose between `423` (locked), `401` with no counter touched (no outstanding
 * code), and `401` with a decrement (wrong code) -- it is never the authority on success. The
 * CAS is.
 */
final class VerifyAuthCode
{
    /**
     * Set by handle() when this attempt was the one that armed the lockout, so the caller can
     * audit `locked_out` at the moment of entry -- the fifth failure still answers 401
     * invalid_code, so the status alone cannot say it happened.
     */
    public bool $lockoutArmed = false;

    /**
     * @throws ApiException 401 invalid_code / pin_invalid, 409 pin_required,
     *                      or 423 account_locked
     */
    public function handle(string $normalisedEmail, string $code, ?string $pin = null): void
    {
        $state = DB::selectOne(<<<'SQL'
            SELECT (code_hash IS NOT NULL
                    AND consumed_at IS NULL
                    AND expires_at > now())                                AS live,
                   (code_hash = decode(:hash, 'hex'))                      AS matches,
                   (locked_until IS NOT NULL AND locked_until > now())     AS locked,
                   GREATEST(CEIL(EXTRACT(EPOCH FROM (locked_until - now())))::int, 1)
                                                                           AS locked_for
              FROM auth_codes
             WHERE email = :email
        SQL, ['email' => $normalisedEmail, 'hash' => IssueAuthCode::hash($code)]);

        // Locked: the presented code is irrelevant, and the lockout is neither extended nor
        // shortened by the attempt.
        if ($state !== null && $state->locked) {
            throw ApiException::locked((int) $state->locked_for);
        }

        // No outstanding code. No counter is created or incremented, so an unsolicited address
        // cannot be driven into lockout without first passing the per-address request limit.
        if ($state === null || ! $state->live) {
            throw ApiException::of(ErrorCode::InvalidCode);
        }

        if ($state->matches) {
            $this->requirePin($normalisedEmail, $pin);
        }

        $consumed = DB::selectOne(<<<'SQL'
            UPDATE auth_codes
               SET consumed_at   = now(),
                   code_hash     = NULL,
                   attempts_left = :attempts,
                   updated_at    = now()
             WHERE email        = :email
               AND consumed_at IS NULL
               AND code_hash    = decode(:hash, 'hex')
               AND expires_at   > now()
               AND (locked_until IS NULL OR locked_until <= now())
            RETURNING email
        SQL, [
            'email' => $normalisedEmail,
            'hash' => IssueAuthCode::hash($code),
            'attempts' => (int) config('skein.auth.max_attempts'),
        ]);

        if ($consumed !== null) {
            return;
        }

        // Either the code was wrong, or another request won the race. The decrement's own
        // predicates make it a no-op in the second case -- the winner already nulled
        // `code_hash` and set `consumed_at` -- so a race loser is never charged an attempt.
        $this->lockoutArmed = $this->recordFailedAttempt($normalisedEmail);

        throw ApiException::of(ErrorCode::InvalidCode);
    }

    /**
     * The second factor, where one is armed.
     *
     * Reads the users row by the normalised email the code row is keyed on. A nonexistent user
     * (first-ever sign-in) or an unarmed one passes silently
     *
     * @throws ApiException 409 pin_required, 401 pin_invalid, 423 account_locked
     */
    private function requirePin(string $normalisedEmail, ?string $pin): void
    {
        $user = DB::selectOne(<<<'SQL'
            SELECT id, pin_hash,
                   (pin_locked_until IS NOT NULL AND pin_locked_until > now())  AS locked,
                   GREATEST(CEIL(EXTRACT(EPOCH FROM (pin_locked_until - now())))::int, 1)
                                                                                AS locked_for
              FROM users
             WHERE email = :email
        SQL, ['email' => $normalisedEmail]);

        if ($user === null || $user->pin_hash === null) {
            return;
        }

        if ($user->locked) {
            throw ApiException::locked((int) $user->locked_for);
        }

        if ($pin === null || $pin === '') {
            throw ApiException::of(ErrorCode::PinRequired);
        }

        if (! Hash::check($pin, (string) $user->pin_hash)) {
            DB::update(<<<'SQL'
                UPDATE users
                   SET pin_locked_until  = CASE WHEN pin_attempts_left - 1 <= 0
                                                THEN now() + make_interval(secs => :lockout)
                                                ELSE pin_locked_until END,
                       pin_attempts_left = CASE WHEN pin_attempts_left - 1 <= 0
                                                THEN :reset
                                                ELSE pin_attempts_left - 1 END
                 WHERE id = :id AND pin_hash IS NOT NULL
                   AND (pin_locked_until IS NULL OR pin_locked_until <= now())
            SQL, [
                'lockout' => (int) config('skein.auth.lockout'),
                'reset' => (int) config('skein.auth.max_attempts'),
                'id' => (int) $user->id,
            ]);

            throw ApiException::of(ErrorCode::PinInvalid);
        }

        DB::update(
            'UPDATE users SET pin_attempts_left = :reset, pin_locked_until = NULL WHERE id = :id',
            ['reset' => (int) config('skein.auth.max_attempts'), 'id' => (int) $user->id],
        );
    }

    /**
     * One statement: decrement, arm the fifteen-minute lockout on the final failure, and null
     * the hash so the outstanding code dies with the budget.
     *
     * @return bool whether this attempt was the one that armed the lockout
     */
    private function recordFailedAttempt(string $normalisedEmail): bool
    {
        $row = DB::selectOne(<<<'SQL'
            UPDATE auth_codes
               SET attempts_left = attempts_left - 1,
                   locked_until  = CASE WHEN attempts_left - 1 <= 0
                                        THEN now() + make_interval(secs => :lockout)
                                        ELSE locked_until END,
                   code_hash     = CASE WHEN attempts_left - 1 <= 0
                                        THEN NULL
                                        ELSE code_hash END,
                   updated_at    = now()
             WHERE email        = :email
               AND consumed_at IS NULL
               AND code_hash   IS NOT NULL
            RETURNING attempts_left
        SQL, [
            'email' => $normalisedEmail,
            'lockout' => (int) config('skein.auth.lockout'),
        ]);

        return $row !== null && (int) $row->attempts_left <= 0;
    }
}
