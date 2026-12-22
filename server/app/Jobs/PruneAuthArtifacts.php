<?php

declare(strict_types=1);

namespace App\Jobs;

use App\Support\EventLog;
use Illuminate\Contracts\Queue\ShouldQueue;
use Illuminate\Foundation\Queue\Queueable;
use Illuminate\Support\Facades\DB;

/**
 * Daily housekeeping for the three auth artefacts that accumulate.
 *
 * Deleting a provisional account is not merely tidiness: it releases the email address for
 * reuse, which is what makes "a subsequent signup with that address creates a new account
 * rather than resuming the deleted one" true. `devices` and `personal_access_tokens` cascade
 * from `users`, so an abandoned signup takes its half-built session with it.
 *
 * Provisional accounts are identified by `username IS NULL` and found through
 * `users_provisional_idx`, the partial index over exactly that predicate.
 */
class PruneAuthArtifacts implements ShouldQueue
{
    use Queueable;

    public int $tries = 3;

    public function __construct()
    {
        $this->onQueue('default');
    }

    public function handle(): void
    {
        $provisional = DB::delete(
            'DELETE FROM users
              WHERE username IS NULL
                AND created_at < now() - make_interval(days => :days)',
            ['days' => (int) config('skein.auth.provisional_ttl_days')],
        );

        // A live lockout outlives its code: `code_hash` is nulled on the fifth failure, so the
        // row's only remaining job is to carry `locked_until`. Deleting it would clear the
        // lockout early, which is why the guard is on the lockout and not on the code.
        $codes = DB::delete(
            'DELETE FROM auth_codes
              WHERE (locked_until IS NULL OR locked_until <= now())
                AND ((expires_at IS NOT NULL AND expires_at < now()) OR consumed_at IS NOT NULL)',
        );

        $events = DB::delete(
            'DELETE FROM auth_events
              WHERE created_at < now() - make_interval(days => :days)',
            ['days' => (int) config('skein.auth.audit_retention_days')],
        );

        EventLog::write('auth.pruned', [
            'provisional_users' => $provisional,
            'auth_codes' => $codes,
            'auth_events' => $events,
        ]);
    }
}
