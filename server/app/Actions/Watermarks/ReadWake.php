<?php

declare(strict_types=1);

namespace App\Actions\Watermarks;

use App\Jobs\SendReadWake;
use App\Support\Presence;
use Illuminate\Support\Facades\DB;

/**
 * The read wake: after a read that moved a user's watermark, each of their own devices that
 * holds a push token, is not revoked and has no live socket gets `{"t":"r","read_cid":…}`, so a
 * phone in a pocket clears the notification for a chat read in the browser.
 * `NotifyLinkedDevices`' shape: one `SELECT`, then one job per device.
 */
final class ReadWake
{
    public static function toOwnDevices(int $userId, int $conversationId): void
    {
        $devices = DB::select(<<<'SQL'
            SELECT id, socket_connected_at, last_seen_at, revoked_at
              FROM devices
             WHERE user_id = :user
               AND revoked_at IS NULL
               AND push_token IS NOT NULL
        SQL, ['user' => $userId]);

        foreach ($devices as $device) {
            if (Presence::rowIsLive($device->socket_connected_at, $device->last_seen_at, $device->revoked_at)) {
                continue;
            }

            SendReadWake::dispatch((int) $device->id, $conversationId);
        }
    }
}
