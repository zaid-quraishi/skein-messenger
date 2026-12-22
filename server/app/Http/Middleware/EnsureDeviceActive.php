<?php

declare(strict_types=1);

namespace App\Http\Middleware;

use App\Exceptions\ApiException;
use App\Support\ErrorCode;
use Closure;
use Illuminate\Http\Request;
use Symfony\Component\HttpFoundation\Response;

/**
 * Second gate on the API route group.
 *
 * Sanctum::authenticateAccessTokensUsing already refuses a token whose device is missing or
 * revoked, so this is belt and braces -- but the two mechanisms fail differently and that is
 * the point: the Sanctum hook covers every guard consumer including /broadcasting/auth, while
 * this covers the case where a future change replaces or forgets that hook. Revocation is not
 * a place to rely on one mechanism.
 */
class EnsureDeviceActive
{
    public function handle(Request $request, Closure $next): Response
    {
        $device = $request->user()?->currentAccessToken()?->device;

        if ($device === null || $device->revoked_at !== null) {
            throw ApiException::of(ErrorCode::Unauthenticated);
        }

        return $next($request);
    }
}
