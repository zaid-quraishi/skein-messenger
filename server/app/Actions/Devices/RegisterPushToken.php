<?php

declare(strict_types=1);

namespace App\Actions\Devices;

use App\Models\Device;
use Illuminate\Support\Facades\DB;

/**
 * Registers, rotates or clears the FCM token of exactly one device.
 *
 * FCM reissues a token to a different installation after a restore or a reinstall, so the same
 * token string can legitimately arrive from a second device while the first still holds it.
 */
final class RegisterPushToken
{
    public function handle(Device $device, ?string $token): void
    {
        if ($device->revoked_at !== null) {
            // devices_revoked_has_no_push_token forbids it, and a revoked device must never be
            // wakeable.
            return;
        }

        if ($token !== null) {
            DB::update(
                'UPDATE devices SET push_token = NULL, updated_at = now()
                  WHERE push_token = :token AND id <> :id',
                ['token' => $token, 'id' => $device->id],
            );
        }

        DB::update(
            'UPDATE devices SET push_token = :token, updated_at = now() WHERE id = :id',
            ['token' => $token, 'id' => $device->id],
        );

        $device->setAttribute('push_token', $token);
    }
}
