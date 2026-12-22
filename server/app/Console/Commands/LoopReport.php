<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Support\EventLog;
use Illuminate\Console\Command;
use React\EventLoop\Loop;

class LoopReport extends Command
{
    protected $signature = 'skein:loop-report {--strict : Exit non-zero when the loop is not uv-backed}';

    protected $description = 'Log which ReactPHP event loop is active and what its file-descriptor ceiling is';

    public function handle(): int
    {
        $loop = class_basename(Loop::get());
        $bounded = $loop === 'StreamSelectLoop';

        $context = [
            'loop' => $loop,
            'ext_uv' => extension_loaded('uv'),
            'fd_ceiling' => $bounded ? 1024 : null,
            'ulimit_nofile' => self::nofile(),
        ];

        if ($bounded) {
            EventLog::warn('reverb.loop', $context);

            $this->warn(
                "Event loop is {$loop}: capped near 1024 file descriptors regardless of ulimit. ".
                'Install ext-uv, or the socket ceiling is ~1024 and connections past it are refused silently.'
            );

            return $this->option('strict') ? self::FAILURE : self::SUCCESS;
        }

        EventLog::write('reverb.loop', $context);
        $this->info("Event loop is {$loop} (ext-uv loaded); no FD_SETSIZE ceiling.");

        return self::SUCCESS;
    }

    /**
     * The soft limit as the process actually sees it. Reported alongside the loop because the
     * two together are the answer: a 10000 ulimit under stream_select still tops out near
     * 1024, and the pair in one log line is what stops that being re-derived under load.
     */
    private static function nofile(): ?int
    {
        if (! function_exists('posix_getrlimit')) {
            return null;
        }

        $limits = posix_getrlimit();

        return isset($limits['soft openfiles']) ? (int) $limits['soft openfiles'] : null;
    }
}
