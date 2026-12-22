<?php

declare(strict_types=1);

namespace App\Support;

use Illuminate\Contracts\Foundation\Application;
use RuntimeException;

final class TestAccountsGuard
{
    public static function assertSafeToBoot(Application $app): void
    {
        $configured = trim((string) config('skein.auth.test_accounts')) !== '';
        $allowed = (bool) config('skein.auth.test_accounts_allow_production');

        if ($configured && $app->environment('production') && ! $allowed) {
            throw new RuntimeException(
                'SKEIN_AUTH_TEST_ACCOUNTS is set under APP_ENV=production. '.
                'This grants a fixed, known sign-in code to every listed address. '.
                'If this is deliberate (e.g. a Play reviewer account), also set '.
                'SKEIN_AUTH_TEST_ACCOUNTS_ALLOW_PRODUCTION=true.',
            );
        }
    }
}
