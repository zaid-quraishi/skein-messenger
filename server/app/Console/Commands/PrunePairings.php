<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Actions\Pairing\PrunePairings as Pruner;
use Illuminate\Console\Command;

/** `skein:prune-pairings` -- the thin wrapper the scheduler invokes. */
class PrunePairings extends Command
{
    protected $signature = 'skein:prune-pairings';

    protected $description = 'Expire pairing sessions and revoke any device left confirmed but uncollected';

    public function handle(Pruner $pruner): int
    {
        $counts = $pruner->handle();

        $this->line(sprintf('revoked=%d deleted=%d', $counts['revoked'], $counts['deleted']));

        return self::SUCCESS;
    }
}
