<?php

declare(strict_types=1);

namespace App\Support;

use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\DB;

/** The `auth_events` audit trail. */
final class AuthAudit
{
    public const CODE_REQUESTED = 'code_requested';

    public const VERIFY_OK = 'verify_ok';

    public const VERIFY_FAILED = 'verify_failed';

    public const LOCKED_OUT = 'locked_out';

    public const RATE_LIMITED = 'rate_limited';

    public const PROFILE_COMPLETED = 'profile_completed';

    public static function record(
        string $email,
        ?string $ip,
        string $outcome,
        ?string $userAgent = null,
    ): void {
        DB::statement(
            'INSERT INTO auth_events (email, ip, outcome, user_agent, created_at)
             VALUES (?, ?::inet, ?, ?, now())',
            [
                mb_substr($email, 0, 254),
                $ip,
                $outcome,
                $userAgent === null ? null : mb_substr($userAgent, 0, 512),
            ],
        );
    }

    /** At most one row per limiter key per window. */
    public static function rateLimited(
        string $limiterKey,
        int $windowSeconds,
        string $email,
        ?string $ip,
        ?string $userAgent = null,
    ): void {
        if (! Cache::add('auth-audit:'.sha1($limiterKey), 1, max($windowSeconds, 1))) {
            return;
        }

        self::record($email, $ip, self::RATE_LIMITED, $userAgent);
    }
}
