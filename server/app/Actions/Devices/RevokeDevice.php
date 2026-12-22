<?php

declare(strict_types=1);

namespace App\Actions\Devices;

use App\Events\ConnectionRevoked;
use App\Models\Device;
use App\Support\EventLog;
use App\Support\ReverbAdmin;
use Illuminate\Support\Facades\DB;
use Throwable;

/**
 * Revocation, in one transaction and idempotent in both directions.
 *
 * `revoked_at` is set only when it is null, so a repeat call leaves the original timestamp --
 * which matters because last-seen freezes at revocation and rewriting the timestamp would
 * un-freeze it.
 *
 * The push token is nulled in the same statement: `devices_revoked_has_no_push_token` forbids a
 * revoked device from holding one, so the CHECK makes "a revoked device can never be woken"
 * impossible to forget rather than merely documented.
 */
final class RevokeDevice
{
    /** `$reason` travels onto `ConnectionRevoked`'s wire frame unchanged. */
    public function handle(Device $device, string $reason = 'revoked'): void
    {
        $userId = (int) $device->user_id;
        $deviceId = (int) $device->id;

        DB::transaction(function () use ($device, $userId, $deviceId, $reason): void {
            DB::update(
                'UPDATE devices
                    SET revoked_at = COALESCE(revoked_at, now()),
                        push_token = NULL,
                        updated_at = now()
                  WHERE id = :id',
                ['id' => $device->id],
            );

            DB::delete('DELETE FROM personal_access_tokens WHERE device_id = :id', ['id' => $device->id]);

            /*
             * After commit, so a rolled-back revocation never kills a live socket. Two
             * mechanisms, deliberately: the publish is cooperative and instantaneous and
             * survives an unreachable Reverb API, while terminate is the one that does not
             * need the client's co-operation.
             */
            DB::afterCommit(function () use ($userId, $deviceId, $reason): void {
                try {
                    ConnectionRevoked::dispatch($deviceId, $reason);
                } catch (Throwable $e) {
                    report($e);
                }

                ReverbAdmin::terminateConnections($userId, $deviceId);

                EventLog::write('device.revoked', ['device_id' => $deviceId, 'user_id' => $userId, 'reason' => $reason]);
            });
        });

        $device->refresh();
    }
}
