<?php

declare(strict_types=1);

namespace App\Actions\Pairing;

use App\Actions\Devices\RevokeDevice;
use App\Models\Device;
use App\Support\EventLog;
use Illuminate\Support\Facades\DB;

/**
 * Expired pairing sessions, and the one thing an expiry can leave behind.
 *
 * A session confirmed but never collected leaves a device that cannot AUTHENTICATE -- no token
 * was ever minted for it, because minting happens at collection and collection never came. It
 * is harmless in the sense that matters (nothing can be presented as its credential) and wrong
 * in the sense that shows: it sits in its owner's device list looking like a session, and "no
 * device outlives its pairing in a state where a credential could later be issued for it" has
 * to be true of the record and not merely of the token.
 */
final class PrunePairings
{
    public function __construct(private readonly RevokeDevice $revoke) {}

    /** @return array{revoked: int, deleted: int} */
    public function handle(): array
    {
        /*
         * Confirmed, uncollected, expired, and the device is still live. The join is what
         * keeps the pruner from re-revoking a device the owner already revoked by hand --
         * `RevokeDevice` is idempotent on the row, but it would publish a second `conn.close`
         * and make a second Reverb call for nothing.
         */
        $stranded = DB::select(<<<'SQL'
            SELECT p.device_id
              FROM pairing_codes p
              JOIN devices d ON d.id = p.device_id
             WHERE p.expires_at   <= now()
               AND p.confirmed_at IS NOT NULL
               AND p.consumed_at  IS NULL
               AND d.revoked_at   IS NULL
        SQL);

        foreach ($stranded as $row) {
            $device = Device::query()->find($row->device_id);

            if ($device !== null) {
                $this->revoke->handle($device);
            }
        }

        $deleted = DB::delete('DELETE FROM pairing_codes WHERE expires_at <= now()');

        EventLog::write('pairing.pruned', [
            'revoked_devices' => count($stranded),
            'pairing_codes' => $deleted,
        ]);

        return ['revoked' => count($stranded), 'deleted' => $deleted];
    }
}
