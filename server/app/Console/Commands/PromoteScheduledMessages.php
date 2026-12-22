<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Actions\Scheduling\PromoteScheduledMessages as Promoter;
use Illuminate\Console\Command;

/**
 * `skein:promote-scheduled` -- the thin wrapper the scheduler invokes every minute.
 *
 * All of the reasoning lives in `App\Actions\Scheduling\PromoteScheduledMessages`: the
 * claim-and-send transaction, the lock order at position zero, and why `promoted_at` means "the
 * promoter has finished with this row" rather than "a message exists". This class exists so the
 * action is reachable from `routes/console.php` and by hand, and so that a manual re-run --
 * which `client_id` idempotency makes provably a no-op -- is one command rather than a tinker
 * session.
 */
class PromoteScheduledMessages extends Command
{
    protected $signature = 'skein:promote-scheduled';

    protected $description = 'Promote due scheduled messages through the ordinary send action';

    public function handle(Promoter $promoter): int
    {
        $counts = $promoter->handle();

        $this->line(sprintf(
            'due=%d promoted=%d refused=%d deferred=%d skipped=%d',
            $counts['due'], $counts['promoted'], $counts['refused'], $counts['deferred'], $counts['skipped'],
        ));

        return self::SUCCESS;
    }
}
