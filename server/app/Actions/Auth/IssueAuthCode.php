<?php

declare(strict_types=1);

namespace App\Actions\Auth;

use App\Support\EventLog;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;
use LogicException;
use Random\RandomException;

/** Mints one verification code for one normalised address. */
final class IssueAuthCode
{
    /**
     * @return array{code: string, expires_at: CarbonImmutable}|null
     *
     * @throws RandomException
     */
    public function handle(string $normalisedEmail): ?array
    {
        $code = $this->generateCode($normalisedEmail);
        $ttl = (int) config('skein.auth.code_ttl');

        $row = DB::selectOne(<<<'SQL'
            INSERT INTO auth_codes
                (email, code_hash, expires_at, attempts_left, locked_until,
                 issued_at, consumed_at, updated_at)
            VALUES
                (:email, decode(:hash, 'hex'), now() + make_interval(secs => :ttl),
                 :attempts, NULL, now(), NULL, now())
            ON CONFLICT (email) DO UPDATE
               SET code_hash     = EXCLUDED.code_hash,
                   expires_at    = EXCLUDED.expires_at,
                   attempts_left = EXCLUDED.attempts_left,
                   locked_until  = NULL,
                   issued_at     = now(),
                   consumed_at   = NULL,
                   updated_at    = now()
            RETURNING expires_at
        SQL, [
            'email' => $normalisedEmail,
            'hash' => self::hash($code),
            'ttl' => $ttl,
            'attempts' => (int) config('skein.auth.max_attempts'),
        ]);

        if ($row === null) {
            return null;
        }

        return [
            'code' => $code,
            'expires_at' => CarbonImmutable::parse($row->expires_at),
        ];
    }

    /**
     * Exactly six decimal digits from a CSPRNG over the full 000000-999999 range, leading zeros
     * preserved -- `042318` is a valid code and must be delivered as six characters, not as
     * `42318`.
     *
     * UNLESS `$email` is LISTED in `SKEIN_AUTH_TEST_ACCOUNTS`, and then that one address gets
     * its configured code.
     *
     * @throws RandomException
     * @throws LogicException when a listed code is not exactly `code_length` digits
     */
    private function generateCode(string $email): string
    {
        $length = (int) config('skein.auth.code_length');
        $accounts = self::testAccounts();
        $fixed = $accounts[$email] ?? $accounts['*'] ?? null;

        if ($fixed !== null) {
            if (preg_match('/\A[0-9]{'.$length.'}\z/', $fixed) !== 1) {
                throw new LogicException("SKEIN_AUTH_TEST_ACCOUNTS code for {$email} must be exactly {$length} digits.");
            }

            EventLog::warn('auth.fixed_code_issued', ['email' => $email]);

            return $fixed;
        }

        return str_pad(
            (string) random_int(0, 10 ** $length - 1),
            $length,
            '0',
            STR_PAD_LEFT,
        );
    }

    /**
     * `SKEIN_AUTH_TEST_ACCOUNTS`, parsed: `email:code,email:code,...`, blank or malformed
     * entries dropped rather than throwing, and the per-entry digit-count check left to {@see
     * self::generateCode()}, which is the one place that already has to fail loudly for the
     * address it is actually issuing a code to.
     *
     * @return array<string, string> address (lowercase, as stored) -> code
     */
    private static function testAccounts(): array
    {
        $raw = trim((string) config('skein.auth.test_accounts'));

        if ($raw === '') {
            return [];
        }

        $map = [];

        foreach (explode(',', $raw) as $entry) {
            $pair = explode(':', trim($entry), 2);

            if (count($pair) !== 2 || $pair[0] === '' || $pair[1] === '') {
                continue;
            }

            $map[mb_strtolower(trim($pair[0]))] = trim($pair[1]);
        }

        return $map;
    }

    /**
     * sha256(code || pepper), returned as hex so it binds to `bytea` through
     * `decode(:hash,'hex')` without any driver-specific binary parameter handling. The pepper
     * is derived from APP_KEY, so a database dump alone does not permit an offline search over
     * a six-digit space.
     */
    public static function hash(string $code): string
    {
        return hash('sha256', $code.self::pepper());
    }

    private static function pepper(): string
    {
        $key = (string) config('app.key');

        if (str_starts_with($key, 'base64:')) {
            $key = (string) base64_decode(substr($key, 7), true);
        }

        return hash_hmac('sha256', 'skein:auth-code-pepper', $key, true);
    }
}
