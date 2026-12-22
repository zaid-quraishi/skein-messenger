<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Actions\Stories\SweepStories;
use Illuminate\Console\Command;

/**
 * `skein:sweep-stories` — the thin wrapper the scheduler invokes every minute, the promoter's
 * and `skein:sweep-expired`'s exact shape: the reasoning lives in the action, and a manual
 * re-run is provably a no-op because the worklist rows are hard-deleted by the sweep itself.
 */
class SweepStoriesCommand extends Command
{
    protected $signature = 'skein:sweep-stories';

    protected $description = 'Hard-delete stories past their 24-hour expiry, rows then files, with an orphan pass';

    public function handle(SweepStories $sweep): int
    {
        $counts = $sweep->handle();

        $this->line(sprintf(
            'due=%d swept=%d files=%d failed_files=%d',
            $counts['due'], $counts['swept'], $counts['files'], $counts['failed_files'],
        ));

        return $counts['failed_files'] === 0 ? self::SUCCESS : self::FAILURE;
    }
}
