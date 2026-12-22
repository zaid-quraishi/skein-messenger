<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Actions\Users\SweepSavedMessages as SweepAction;
use Illuminate\Console\Command;

/**
 * `skein:sweep-saved-messages` -- the thin wrapper the scheduler invokes every minute,
 * `skein:sweep-expired`'s exact shape and for its exact reasons: all the reasoning lives in
 * the action, this class exists so the sweep is reachable from `routes/console.php` and by
 * hand, and a manual re-run is provably a no-op because the tombstone transaction is
 * idempotent against its own worklist.
 *
 * The idle cost is one indexed scan returning zero rows and one log line.
 */
class SweepSavedMessages extends Command
{
    protected $signature = 'skein:sweep-saved-messages';

    protected $description = "Tombstone every deleted account's Saved Messages, through the ordinary delete transaction";

    public function handle(SweepAction $sweep): int
    {
        $counts = $sweep->handle();

        $this->line(sprintf(
            'due=%d swept=%d skipped=%d failed=%d',
            $counts['due'], $counts['swept'], $counts['skipped'], $counts['failed'],
        ));

        return $counts['failed'] === 0 ? self::SUCCESS : self::FAILURE;
    }
}
