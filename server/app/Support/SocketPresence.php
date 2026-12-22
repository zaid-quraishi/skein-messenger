<?php

declare(strict_types=1);

namespace App\Support;

use Illuminate\Support\Facades\DB;

/**
 * The two presence transitions, shared verbatim by both signal paths:
 *
 * - `ReverbWebhookController`, the Pusher-contract webhook receiver, written for the day Reverb
 *   emits outbound webhooks;
 * - the `Laravel\Reverb\Events\ChannelCreated` / `ChannelRemoved` listeners, which run
 *   in-process inside `reverb:start` and are the path that actually fires today (Reverb v1
 *   emits no outbound webhooks -- channels.php's own deviation note).
 */
final class SocketPresence
{
    public static function connected(int $deviceId): void
    {
        DB::update(
            'UPDATE devices
                SET socket_connected_at = now(),
                    last_seen_at = GREATEST(last_seen_at, now()),
                    updated_at = now()
              WHERE id = :id AND revoked_at IS NULL',
            ['id' => $deviceId],
        );

        EventLog::write('presence.connected', ['device_id' => $deviceId]);
    }

    public static function disconnected(int $deviceId): void
    {
        DB::update(
            'UPDATE devices
                SET socket_connected_at = NULL,
                    last_seen_at = GREATEST(last_seen_at, now()),
                    updated_at = now()
              WHERE id = :id AND revoked_at IS NULL',
            ['id' => $deviceId],
        );

        EventLog::write('presence.disconnected', ['device_id' => $deviceId]);
    }

    /**
     * `private-device.{id}` or `presence-device.{id}` -> id; null for every other channel
     * shape. Both prefixes: the device channel is presence-capable now, so a device connecting
     * under either name still drives the same presence stamp.
     */
    public static function deviceIdFromChannel(string $channel): ?int
    {
        foreach (['private-device.', 'presence-device.'] as $prefix) {
            if (str_starts_with($channel, $prefix)) {
                $id = substr($channel, strlen($prefix));

                return ctype_digit($id) ? (int) $id : null;
            }
        }

        return null;
    }
}
