<?php

declare(strict_types=1);

namespace App\Actions\Users;

use Illuminate\Support\Facades\DB;

/**
 * Set the caller's read-receipts disclosure.
 *
 * `SetPresenceVisibility`'s twin, and every sentence of that file's argument applies verbatim:
 * this is a PRIVATE setting that must reach NOBODY, so it is a raw single-column UPDATE that
 * deliberately does not touch `updated_at` -- riding `PATCH /me/profile` would make a private
 * act observable as delta activity at the exact moment the user changed a setting about being
 * watched.
 */
final class SetReadReceipts
{
    public function handle(int $userId, bool $enabled): bool
    {
        DB::update(
            'UPDATE users SET read_receipts = :enabled WHERE id = :id',
            ['enabled' => $enabled, 'id' => $userId],
        );

        return $enabled;
    }
}
