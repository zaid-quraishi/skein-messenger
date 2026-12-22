<?php

declare(strict_types=1);

namespace App\Actions\Pairing;

use App\Jobs\SendPushNotification;
use App\Models\Device;
use App\Models\User;
use App\Support\EventLog;
use Illuminate\Support\Facades\DB;

/**
 * "A device was linked", to the account's other devices, through the push path that already
 * exists.
 */
final class NotifyLinkedDevices
{
    public function handle(User $user, Device $linked, ?int $confirmingDeviceId): void
    {
        $devices = DB::select(<<<'SQL'
            SELECT id
              FROM devices
             WHERE user_id      = :user
               AND revoked_at  IS NULL
               AND push_token  IS NOT NULL
               AND id          <> :linked
               AND id          <> :confirming
        SQL, [
            'user' => $user->id,
            'linked' => $linked->id,
            // A confirmation always arrives on a device, so this is only ever null in a caller
            // that has no token behind it; -1 matches no row.
            'confirming' => $confirmingDeviceId ?? -1,
        ]);

        foreach ($devices as $device) {
            SendPushNotification::dispatch(
                (int) $device->id,
                null,
                null,
                SendPushNotification::TYPE_LINK,
            );
        }

        EventLog::write('pairing.notified', [
            'user_id' => (int) $user->id,
            'device_id' => (int) $linked->id,
            'recipients' => count($devices),
        ]);
    }
}
