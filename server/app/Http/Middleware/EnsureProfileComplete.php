<?php

declare(strict_types=1);

namespace App\Http\Middleware;

use App\Exceptions\ApiException;
use App\Support\ErrorCode;
use Closure;
use Illuminate\Http\Request;
use Symfony\Component\HttpFoundation\Response;

/**
 * The provisional restriction, keyed on `users.username IS NULL`.
 *
 * Deliberately NOT a Sanctum ability.
 */
class EnsureProfileComplete
{
    public function handle(Request $request, Closure $next): Response
    {
        $user = $request->user();

        if ($user === null) {
            // Unreachable behind auth:sanctum, but "no credential" is 401 and never 403 --
            // collapsing the two would tell an anonymous caller that the route exists for
            // someone.
            throw ApiException::of(ErrorCode::Unauthenticated);
        }

        // Second backstop for a deleted account, beside `AppServiceProvider`'s Sanctum guard --
        // `username` alone cannot see it, because a tombstone keeps the handle forever.
        // Unreachable in the same request the guard already covers, and kept anyway: this
        // middleware's whole reason to exist is reading the user's CURRENT row rather than
        // trusting anything baked into the token, and a deleted account is exactly such a state
        // change.
        if ($user->deleted_at !== null) {
            throw ApiException::of(ErrorCode::Unauthenticated);
        }

        if ($user->username === null) {
            throw ApiException::of(ErrorCode::ProfileRequired);
        }

        return $next($request);
    }
}
