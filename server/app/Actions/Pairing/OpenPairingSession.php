<?php

declare(strict_types=1);

namespace App\Actions\Pairing;

use App\Support\PairingCode;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;
use Random\RandomException;

/** Opens one pairing session for a client that holds no credential. */
final class OpenPairingSession
{
    /**
     * @return array{code: string, secret: string, expires_at: CarbonImmutable}
     *
     * @throws RandomException
     */
    public function handle(?string $deviceName): array
    {
        $code = PairingCode::generate();
        $secret = PairingCode::generateSecret();

        /*
         * A plain INSERT rather than an upsert, and the difference from `IssueAuthCode` is the
         * point: there the address is the key, so a second request for one address must
         * REPLACE the outstanding code. Here the code IS the key, so every session is its own
         * row and "at most one live session per code" needs no ON CONFLICT clause -- the
         * primary key is the whole mechanism.
         */
        $row = DB::selectOne(<<<'SQL'
            INSERT INTO pairing_codes
                (code_hash, secret_hash, device_name, expires_at, attempts_left,
                 device_id, confirmed_at, consumed_at, created_at)
            VALUES
                (decode(:code, 'hex'), decode(:secret, 'hex'), :name,
                 now() + make_interval(secs => :ttl), :attempts,
                 NULL, NULL, NULL, now())
            RETURNING expires_at
        SQL, [
            'code' => PairingCode::hashCode($code),
            'secret' => PairingCode::hashSecret($secret),
            'name' => mb_substr(trim((string) $deviceName), 0, 64),
            'ttl' => (int) config('skein.pairing.code_ttl'),
            'attempts' => (int) config('skein.pairing.max_attempts'),
        ]);

        return [
            'code' => $code,
            'secret' => $secret,
            'expires_at' => CarbonImmutable::parse($row->expires_at),
        ];
    }
}
