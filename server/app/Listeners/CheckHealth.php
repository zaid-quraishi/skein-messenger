<?php

declare(strict_types=1);

namespace App\Listeners;

use Illuminate\Foundation\Events\DiagnosingHealth;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Redis;
use RuntimeException;
use Throwable;

final class CheckHealth
{
    /**
     * Two seconds, internally, per dependency. The orchestrator's own probe timeout is five
     * seconds; a check that outlives it is reported as a timeout with no indication of which
     * dependency was the slow one.
     */
    private const TIMEOUT_SECONDS = 2;

    public function handle(DiagnosingHealth $event): void
    {
        $this->check('postgres', function (): void {
            // A bounded statement_timeout on this connection only, so a database that is up
            // but wedged fails the probe instead of hanging it. SET LOCAL would need a
            // transaction; this connection is discarded at the end of the request either way.
            DB::statement('SET statement_timeout = '.(self::TIMEOUT_SECONDS * 1000));
            DB::select('select 1');
        });

        $this->check('redis', function (): void {
            Redis::connection()->client()->ping();
        });
    }

    private function check(string $dependency, callable $probe): void
    {
        $started = microtime(true);

        try {
            $probe();
        } catch (Throwable $e) {
            throw new RuntimeException("health check failed: {$dependency}", previous: $e);
        }

        if (microtime(true) - $started > self::TIMEOUT_SECONDS) {
            throw new RuntimeException("health check timed out: {$dependency}");
        }
    }
}
