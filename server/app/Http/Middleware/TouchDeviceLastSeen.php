<?php

declare(strict_types=1);

namespace App\Http\Middleware;

use Closure;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\DB;
use Symfony\Component\HttpFoundation\Response;

/**
 * `devices.last_seen_at` is the system's only presence signal -- there is no separate presence
 * store, by specification -- so every authenticated request from a device refreshes it.
 *
 * Three properties, each load-bearing:
 *
 * - `GREATEST`-guarded, so a request that was queued behind a slower one can never move the
 *   watermark backwards.
 */
class TouchDeviceLastSeen
{
    public function handle(Request $request, Closure $next): Response
    {
        $device = $request->user()?->currentAccessToken()?->device;

        if ($device !== null && $device->revoked_at === null) {
            $interval = (int) config('skein.presence.heartbeat_interval');

            if (Cache::add('dev-seen:'.$device->id, 1, $interval)) {
                DB::update(
                    'UPDATE devices
                        SET last_seen_at = GREATEST(last_seen_at, now()), updated_at = now()
                      WHERE id = :id AND revoked_at IS NULL',
                    ['id' => $device->id],
                );
            }
        }

        return $next($request);
    }
}
