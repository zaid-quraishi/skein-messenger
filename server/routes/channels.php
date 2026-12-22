<?php

use App\Models\User;
use Illuminate\Support\Facades\Broadcast;
use Illuminate\Support\Facades\DB;

/*
 * Broadcast channels
 *
 * The socket is RECEIVE-ONLY. Reverb's entire job is authenticated channel subscription plus
 * broadcast: there is no inbound validation, no inbound rate limiting and no application
 * backpressure logic, because a client cannot publish anything.
 *
 * Every connection subscribes to exactly two channels.
 */

/*
 * user.{id} carries ALL conversation events -- msg.new, msg.edit, msg.delete, read.update,
 * delivered.update, typing. One publish per participant regardless of how many devices they
 * hold.
 */
Broadcast::channel(
    'user.{userId}',
    fn (User $user, int $userId) => (int) $user->id === $userId ? ['id' => (int) $user->id] : false,
);

/*
 * device.{id} carries NO conversation content. It exists for two things: the occupancy webhooks
 * that drive presence, and device-targeted control frames (conn.close).
 */
Broadcast::channel('device.{deviceId}', function (User $user, int $deviceId): array|false {
    if ((int) ($user->currentAccessToken()?->device_id) !== $deviceId) {
        return false;
    }

    /* Presence stamp, and a deliberate deviation worth stating plainly. */
    DB::update(
        'UPDATE devices
            SET socket_connected_at = now(),
                last_seen_at = GREATEST(last_seen_at, now()),
                updated_at = now()
          WHERE id = :id AND revoked_at IS NULL',
        ['id' => $deviceId],
    );

    return ['id' => $deviceId];
});
