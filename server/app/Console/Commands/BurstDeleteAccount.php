<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Actions\Users\DeleteAccount;
use App\Models\User;
use Illuminate\Console\Command;
use Throwable;

/**
 * `skein:burst-send`'s counterpart for account deletion. The concurrency suite needs a real,
 * separate OS process holding its own Postgres connection -- a thread cannot produce a genuine
 * interleaving of two Postgres backends at READ COMMITTED, and mocking `DB::transaction`
 * contention only proves the mock works.
 *
 * Calls `DeleteAccount::handle()` directly -- the same action the route calls
 */
class BurstDeleteAccount extends Command
{
    protected $signature = 'skein:burst-delete-account {--user= : User id to delete}';

    protected $description = 'Delete one account through the DeleteAccount action (concurrency suite)';

    public function handle(DeleteAccount $delete): int
    {
        $userId = (int) $this->option('user');

        if ($userId <= 0) {
            $this->error('--user is required.');

            return self::INVALID;
        }

        $user = User::query()->findOrFail($userId);

        try {
            $delete->handle($user, (string) $user->username);
            $this->line("OK\t{$userId}");

            return self::SUCCESS;
        } catch (Throwable $e) {
            // Never swallowed: a 40P01 here means the lock-order invariant this command exists
            // to exercise has been broken, and the whole point of the concurrency suite is
            // that it shows up.
            $this->line("ERR\t{$userId}\t".str_replace(["\n", "\t"], ' ', $e->getMessage()));

            return self::FAILURE;
        }
    }
}
