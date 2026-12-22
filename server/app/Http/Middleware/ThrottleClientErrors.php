<?php

declare(strict_types=1);

namespace App\Http\Middleware;

use App\Actions\Devices\RevokeDevice;
use App\Exceptions\ApiException;
use App\Models\Device;
use App\Support\EventLog;
use Closure;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\RateLimiter;
use Symfony\Component\HttpFoundation\Response;

class ThrottleClientErrors
{
    private const MAX_ERRORS = 60;

    private const WINDOW = 60;

    public function handle(Request $request, Closure $next): Response
    {
        $deviceId = $request->user()?->currentAccessToken()?->device_id;

        if ($deviceId === null) {
            return $next($request);
        }

        $key = 'client-errors:'.$deviceId;

        if (RateLimiter::tooManyAttempts($key, self::MAX_ERRORS)) {
            throw ApiException::rateLimited(RateLimiter::availableIn($key));
        }

        $response = $next($request);

        $status = $response->getStatusCode();

        /*
         * Two statuses are excluded, both because a CORRECT client produces them in bulk
         * through no fault of its own.
         *
         * 429: a throttled client producing 429s must not be able to drive itself into
         * termination through the throttle itself.
         */
        if ($status >= 400 && $status < 500 && $status !== 429 && $status !== 410) {
            RateLimiter::hit($key, self::WINDOW);

            if (RateLimiter::tooManyAttempts($key, self::MAX_ERRORS)) {
                $this->terminateSocket((int) $deviceId);
            }
        }

        return $response;
    }

    private function terminateSocket(int $deviceId): void
    {
        $device = Device::query()->find($deviceId);

        if ($device === null || $device->revoked_at !== null) {
            return;
        }

        EventLog::warn('client.error_threshold', ['device_id' => $deviceId]);

        // 'client_errors': this is an AUTOMATED revoker, same as the pairing prune, and a
        // client seeing `conn.close` needs to be able to tell the two apart from a person
        // revoking the device on purpose.
        app(RevokeDevice::class)->handle($device, 'client_errors');
    }
}
