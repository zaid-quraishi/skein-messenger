<?php

declare(strict_types=1);

namespace App\Actions\Pairing;

use App\Actions\Devices\IssueDeviceToken;
use App\Models\Device;
use App\Support\EventLog;
use App\Support\PairingCode;
use Illuminate\Support\Facades\DB;

/** The browser's half of the exchange, addressed by the SECRET. */
final class CollectPairing
{
    public function __construct(private readonly IssueDeviceToken $tokens) {}

    /**
     * @return array{status: 'linked', token: string, device: Device}|array{status: 'pending'}|null
     *                                                                                              null when the session is expired, consumed, revoked or unknown
     */
    public function handle(string $presentedSecret): ?array
    {
        $hash = PairingCode::hashSecret($presentedSecret);

        $collected = DB::transaction(function () use ($hash): ?array {
            $claimed = DB::selectOne(<<<'SQL'
                UPDATE pairing_codes p
                   SET consumed_at = now()
                 WHERE p.secret_hash  = decode(:hash, 'hex')
                   AND p.expires_at   > now()
                   AND p.confirmed_at IS NOT NULL
                   AND p.consumed_at  IS NULL
                   AND p.device_id    IS NOT NULL
                   AND EXISTS (
                         SELECT 1 FROM devices d
                          WHERE d.id = p.device_id AND d.revoked_at IS NULL
                       )
                RETURNING p.device_id
            SQL, ['hash' => $hash]);

            if ($claimed === null) {
                return null;
            }

            $device = Device::query()->findOrFail($claimed->device_id);

            return [
                'status' => 'linked',
                'token' => $this->tokens->handle($device->user, $device),
                'device' => $device,
            ];
        });

        if ($collected !== null) {
            EventLog::write('pairing.collected', [
                'user_id' => (int) $collected['device']->user_id,
                'device_id' => (int) $collected['device']->id,
            ]);

            return $collected;
        }

        /*
         * Not collectable. Exactly one further question is asked, and it is the only one a
         * poller is entitled to an answer to: is this session still waiting for a phone?
         * Everything else -- expired, consumed, revoked, pruned, never existed -- is one
         * answer, decided by one predicate for the reason `ConfirmPairing` states.
         */
        $pending = DB::selectOne(<<<'SQL'
            SELECT 1
              FROM pairing_codes
             WHERE secret_hash   = decode(:hash, 'hex')
               AND expires_at    > now()
               AND confirmed_at IS NULL
               AND consumed_at  IS NULL
               AND attempts_left > 0
        SQL, ['hash' => $hash]);

        return $pending === null ? null : ['status' => 'pending'];
    }
}
