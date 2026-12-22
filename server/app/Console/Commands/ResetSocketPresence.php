<?php

declare(strict_types=1);

namespace App\Console\Commands;

use Illuminate\Console\Command;
use Illuminate\Support\Facades\DB;

/**
 * Called from the Reverb container's entrypoint, before `reverb:start`.
 *
 * A Reverb process that is killed never fires `channel_vacated`, so every device it was
 * serving keeps `socket_connected_at` set and looks live to the fan-out job. The
 * `last_seen_at` term in the liveness predicate heals that within three heartbeat intervals --
 * but three intervals is three intervals of suppressed notifications, and this makes the
 * recovery immediate instead.
 */
class ResetSocketPresence extends Command
{
    protected $signature = 'skein:reset-socket-presence';

    protected $description = 'Clear socket_connected_at on every device (run before reverb:start)';

    public function handle(): int
    {
        $cleared = DB::update('UPDATE devices SET socket_connected_at = NULL WHERE socket_connected_at IS NOT NULL');

        $this->info("Cleared socket presence on {$cleared} device(s).");

        return self::SUCCESS;
    }
}
