<?php

declare(strict_types=1);

namespace App\Support;

use App\Exceptions\ApiException;
use Illuminate\Http\Request;

/** Bridges a named limiter's rejection into the one error envelope. */
final class LimiterRejection
{
    /**
     * @param  array<string, mixed>  $headers
     *
     * @throws ApiException always
     */
    public static function auth(
        Request $request,
        array $headers,
        string $limiterKey,
        int $windowSeconds,
    ): never {
        $retryAfter = max((int) ($headers['Retry-After'] ?? $windowSeconds), 1);

        AuthAudit::rateLimited(
            $limiterKey,
            $retryAfter,
            Normalise::email($request->input('email', '')),
            $request->ip(),
            $request->userAgent(),
        );

        throw ApiException::rateLimited($retryAfter);
    }
}
