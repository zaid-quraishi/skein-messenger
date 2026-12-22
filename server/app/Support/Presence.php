<?php

declare(strict_types=1);

namespace App\Support;

use App\Models\Device;
use Carbon\CarbonImmutable;

/**
 * The push-versus-socket predicate, and it has to be right in one direction.
 *
 * A false "connected" SUPPRESSES a notification: invisible, and the user blames the app. A
 * false "disconnected" sends a spurious push: harmless, because the client's response to any
 * push is a cursor-based sync that returns nothing new. The predicate is therefore deliberately
 * biased toward "not live".
 */
final class Presence
{
    public static function isLive(Device $device): bool
    {
        if ($device->socket_connected_at === null || $device->revoked_at !== null) {
            return false;
        }

        return $device->last_seen_at->greaterThan(self::staleBefore());
    }

    /**
     * The same predicate expressed for a raw row, so the fan-out snapshot can evaluate it
     * without hydrating a model per device.
     */
    public static function rowIsLive(?string $socketConnectedAt, ?string $lastSeenAt, ?string $revokedAt): bool
    {
        if ($socketConnectedAt === null || $revokedAt !== null || $lastSeenAt === null) {
            return false;
        }

        return CarbonImmutable::parse($lastSeenAt)->greaterThan(self::staleBefore());
    }

    public static function staleBefore(): CarbonImmutable
    {
        $window = (int) config('skein.presence.liveness_multiplier')
            * (int) config('skein.presence.heartbeat_interval');

        return CarbonImmutable::now()->subSeconds($window);
    }
}
