<?php

declare(strict_types=1);

namespace App\Support;

use Illuminate\Support\Facades\Http;
use Throwable;

/**
 * The small slice of Reverb's Pusher-compatible HTTP API we drive directly.
 *
 * `terminate_connections` targets the composite identity a connection signed in with
 * (`u{userId}:d{deviceId}`), so revoking one device does not drop the user's other sessions.
 *
 * Every call is best-effort and swallows its failure: `conn.close` has already been published
 * on the device channel, and the token row is already gone, so an unreachable Reverb costs at
 * most a socket that keeps receiving until it reconnects -- never a failed revocation.
 */
final class ReverbAdmin
{
    public static function terminateConnections(int $userId, int $deviceId): bool
    {
        $app = (array) (config('reverb.apps.apps.0') ?? []);

        $appId = (string) ($app['app_id'] ?? '');
        $key = (string) ($app['key'] ?? '');
        $secret = (string) ($app['secret'] ?? '');

        if ($appId === '' || $key === '' || $secret === '') {
            return false;
        }

        $options = (array) ($app['options'] ?? []);
        $scheme = (string) ($options['scheme'] ?? 'http');
        $host = (string) ($options['host'] ?? '127.0.0.1');
        $port = (int) ($options['port'] ?? 8080);

        $path = "/apps/{$appId}/users/u{$userId}:d{$deviceId}/terminate_connections";

        $query = [
            'auth_key' => $key,
            'auth_timestamp' => (string) time(),
            'auth_version' => '1.0',
            'body_md5' => md5('{}'),
        ];

        ksort($query);

        $toSign = "POST\n{$path}\n".http_build_query($query);
        $query['auth_signature'] = hash_hmac('sha256', $toSign, $secret);

        try {
            $response = Http::timeout(3)
                ->withBody('{}', 'application/json')
                ->post("{$scheme}://{$host}:{$port}{$path}?".http_build_query($query));

            if (! $response->successful()) {
                // Non-2xx is not a Throwable -- the catch below never sees it, so this is a
                // SEPARATE warning, not a duplicate.
                EventLog::warn('reverb.terminate.failed', [
                    'device_id' => $deviceId,
                    'reason' => 'http_'.$response->status(),
                ]);
            }

            return $response->successful();
        } catch (Throwable $e) {
            EventLog::warn('reverb.terminate.failed', [
                'device_id' => $deviceId,
                'reason' => $e->getMessage(),
            ]);

            return false;
        }
    }
}
