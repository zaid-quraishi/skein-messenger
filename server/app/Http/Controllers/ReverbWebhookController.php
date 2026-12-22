<?php

declare(strict_types=1);

namespace App\Http\Controllers;

use App\Support\SocketPresence;
use Illuminate\Http\Request;
use Illuminate\Http\Response;

/**
 * Reverb's Pusher-compatible occupancy webhooks, which are what drive presence.
 *
 * The signature is an HMAC over the RAW request body, so it must be verified against
 * `getContent()` and never against a re-encoded parsed array -- key order and whitespace would
 * differ and every legitimate call would fail.
 *
 * Because each device subscribes to its own `private-device.{id}` channel, occupancy of that
 * channel is exactly that device's connection state, and no separate presence store is needed
 * to hold it.
 */
class ReverbWebhookController extends Controller
{
    public function __invoke(Request $request): Response
    {
        $raw = $request->getContent();

        if (! $this->signatureIsValid($request, $raw)) {
            return response()->noContent(401);
        }

        $payload = json_decode($raw, true);

        foreach ($payload['events'] ?? [] as $event) {
            $deviceId = $this->deviceIdFrom((string) ($event['channel'] ?? ''));

            if ($deviceId === null) {
                continue;
            }

            match ($event['name'] ?? '') {
                'channel_occupied' => SocketPresence::connected($deviceId),
                'channel_vacated' => SocketPresence::disconnected($deviceId),
                default => null,
            };
        }

        return response()->noContent();
    }

    private function signatureIsValid(Request $request, string $raw): bool
    {
        $key = (string) $request->header('X-Pusher-Key');
        $signature = (string) $request->header('X-Pusher-Signature');

        foreach ((array) config('reverb.apps.apps', []) as $app) {
            if ((string) ($app['key'] ?? '') !== $key || $key === '') {
                continue;
            }

            return hash_equals(hash_hmac('sha256', $raw, (string) ($app['secret'] ?? '')), $signature);
        }

        return false;
    }

    private function deviceIdFrom(string $channel): ?int
    {
        return SocketPresence::deviceIdFromChannel($channel);
    }
}
