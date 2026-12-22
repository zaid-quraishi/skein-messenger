<?php

declare(strict_types=1);

namespace App\Actions\Pairing;

use App\Actions\Devices\CreateDeviceRecord;
use App\Exceptions\ApiException;
use App\Models\Device;
use App\Models\User;
use App\Support\EventLog;
use App\Support\PairingCode;
use Illuminate\Support\Facades\DB;

/**
 * The phone's half of the exchange: a deliberate act by somebody holding an authenticated
 * device, taking the CODE.
 */
final class ConfirmPairing
{
    public function __construct(
        private readonly CreateDeviceRecord $records,
        private readonly NotifyLinkedDevices $notify,
    ) {}

    /** @throws ApiException 404 not_found, for all six refusal causes alike */
    public function handle(User $user, string $presentedCode): Device
    {
        $hash = PairingCode::hashCode(PairingCode::normalise($presentedCode));

        $device = DB::transaction(function () use ($user, $hash): ?Device {
            $stillLive = DB::selectOne('SELECT deleted_at FROM users WHERE id = :id FOR SHARE', ['id' => $user->id]);

            if ($stillLive === null || $stillLive->deleted_at !== null) {
                return null;
            }

            $claimed = DB::selectOne(<<<'SQL'
                UPDATE pairing_codes
                   SET confirmed_at = now()
                 WHERE code_hash     = decode(:hash, 'hex')
                   AND expires_at    > now()
                   AND confirmed_at IS NULL
                   AND consumed_at  IS NULL
                   AND attempts_left > 0
                RETURNING device_name
            SQL, ['hash' => $hash]);

            if ($claimed === null) {
                return null;
            }

            $device = $this->records->handle($user, [
                'name' => $claimed->device_name,
                'platform' => 'web',
            ]);

            DB::update(
                'UPDATE pairing_codes SET device_id = :device WHERE code_hash = decode(:hash, \'hex\')',
                ['device' => $device->id, 'hash' => $hash],
            );

            return $device;
        });

        if ($device === null) {
            /*
             * Outside the transaction, deliberately: the refusal throws, and a decrement inside
             * a transaction the throw rolls back would count nothing. Guarded on `attempts_left
             * > 0` so it is idempotent at the floor and cannot drive the column negative.
             *
             * A presented value that hashes to no row matches nothing here and charges nobody
             * -- it named no session, so there is no session it could harm. `attempts_left`
             * bounds what may be done to one SESSION; the confirm limiter and the code's own
             * entropy are what bound an actor guessing at the space.
             */
            DB::update(<<<'SQL'
                UPDATE pairing_codes
                   SET attempts_left = attempts_left - 1
                 WHERE code_hash = decode(:hash, 'hex')
                   AND attempts_left > 0
            SQL, ['hash' => $hash]);

            throw ApiException::notFound();
        }

        /* After the transaction commits, so a rolled-back confirmation notifies nobody. */
        $this->notify->handle($user, $device, $this->confirmingDeviceId($user));

        EventLog::write('pairing.confirmed', [
            'user_id' => (int) $user->id,
            'device_id' => (int) $device->id,
        ]);

        return $device;
    }

    /**
     * The device that performed the confirmation, read from the presented credential for the
     * same reason the owner is.
     */
    private function confirmingDeviceId(User $user): ?int
    {
        $deviceId = $user->currentAccessToken()?->device_id;

        return $deviceId === null ? null : (int) $deviceId;
    }
}
