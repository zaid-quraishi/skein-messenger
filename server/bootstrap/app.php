<?php

use App\Exceptions\ApiException;
use App\Http\Middleware\EnsureDeviceActive;
use App\Http\Middleware\EnsureProfileComplete;
use App\Http\Middleware\ThrottleClientErrors;
use App\Http\Middleware\TouchDeviceLastSeen;
use App\Support\ErrorCode;
use Illuminate\Auth\Access\AuthorizationException;
use Illuminate\Auth\AuthenticationException;
use Illuminate\Database\Eloquent\ModelNotFoundException;
use Illuminate\Foundation\Application;
use Illuminate\Foundation\Configuration\Exceptions;
use Illuminate\Foundation\Configuration\Middleware;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Validation\ValidationException;
use Symfony\Component\HttpKernel\Exception\HttpExceptionInterface;

return Application::configure(basePath: dirname(__DIR__))
    ->withRouting(
        web: __DIR__.'/../routes/web.php',
        api: __DIR__.'/../routes/api.php',
        apiPrefix: 'api/v1',
        commands: __DIR__.'/../routes/console.php',
        health: '/up',
    )
    /*
     * The Pusher protocol has no field for a bearer token in the connect handshake -- the
     * connect URL carries only the application key. So the SUBSCRIPTION handshake is the
     * authentication event: the client obtains a socket_id, POSTs {socket_id, channel_name}
     * here with its device token, and Reverb verifies only the HMAC this endpoint returns.
     *
     * A connection that fails this holds an open socket subscribed to nothing: it receives
     * pusher:connection_established and never another frame, and because the socket is
     * receive-only it can send nothing either.
     */
    ->withBroadcasting(
        __DIR__.'/../routes/channels.php',
        ['prefix' => 'api/v1', 'middleware' => ['auth:sanctum', 'throttle:broadcast-auth']],
    )
    ->withMiddleware(function (Middleware $middleware): void {
        /*
         * There is no web login and no `login` route. Without this, an unauthenticated request
         * that does NOT ask for JSON hits Authenticate::unauthenticated() -> route('login') ->
         * a 500 with a RouteNotFoundException — on an API-only app the correct answer is the
         * same 401 the JSON path gets. Found while testing uploads with a bare curl (no Accept
         * header); reproducible on any api/* route.
         */
        $middleware->redirectGuestsTo(fn () => null);

        $middleware->trustProxies(
            at: array_values(array_filter(array_map('trim', explode(',', (string) env(
                'TRUSTED_PROXIES',
                '127.0.0.1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,fc00::/7',
            ))))),
            headers: Request::HEADER_X_FORWARDED_FOR
                | Request::HEADER_X_FORWARDED_PROTO,
        );

        $middleware->api(prepend: [
            'throttle:api',
        ]);

        /*
         * `PATCH /me/profile` is the one route on which "" and null are different REQUESTS, so
         * it is the one route Laravel's global ConvertEmptyStringsToNull must not touch.
         */
        $middleware->trimStrings(except: [
            'sdp',
            'candidate',
        ]);

        $middleware->convertEmptyStringsToNull(except: [
            fn (Request $request): bool => $request->is('api/v1/me/profile'),
        ]);

        $middleware->alias([
            'device.active' => EnsureDeviceActive::class,
            'device.touch' => TouchDeviceLastSeen::class,
            'profile.complete' => EnsureProfileComplete::class,
            'client.errors' => ThrottleClientErrors::class,
        ]);
    })
    ->withExceptions(function (Exceptions $exceptions): void {
        $exceptions->shouldRenderJsonWhen(
            fn (Request $request) => $request->is('api/*') || $request->expectsJson(),
        );

        /*
         * The one error envelope, applied to every route and not only /auth:
         *
         * {"error":{"code","message","fields","retry_after"}}
         *
         * Laravel's default {message, errors} validation body is replaced here rather than
         * per-route, so a client branches on exactly one shape.
         */
        $exceptions->render(function (Throwable $e, Request $request): ?JsonResponse {
            if (! ($request->is('api/*') || $request->expectsJson())) {
                return null;
            }

            [$code, $fields, $retryAfter] = match (true) {
                $e instanceof ApiException => [$e->errorCode, $e->fields, $e->retryAfter],
                $e instanceof ValidationException => [ErrorCode::ValidationFailed, $e->errors(), null],
                $e instanceof AuthenticationException => [ErrorCode::Unauthenticated, [], null],
                $e instanceof AuthorizationException => [ErrorCode::ProfileRequired, [], null],
                $e instanceof ModelNotFoundException => [ErrorCode::NotFound, [], null],
                $e instanceof HttpExceptionInterface => [
                    ErrorCode::fromStatus($e->getStatusCode()),
                    [],
                    (int) ($e->getHeaders()['Retry-After'] ?? 0) ?: null,
                ],
                default => [ErrorCode::ServerError, [], null],
            };

            $payload = ['code' => $code->value, 'message' => $code->message()];

            if ($fields !== []) {
                $payload['fields'] = $fields;
            }

            if ($retryAfter !== null) {
                $payload['retry_after'] = $retryAfter;
            }

            $headers = [];

            if ($retryAfter !== null && in_array($code->status(), [423, 429], true)) {
                $headers['Retry-After'] = (string) $retryAfter;
            }

            return response()->json(['error' => $payload], $code->status(), $headers);
        });
    })->create();
