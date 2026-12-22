<?php

declare(strict_types=1);

namespace App\Actions\Users;

use Illuminate\Support\Facades\DB;

/**
 * Set the caller's presence visibility.
 *
 * @see ReadPresence for the reciprocity this column feeds -- a user who hides
 *      is blinded by the same `WHERE` that hides them.
 */
final class SetPresenceVisibility
{
    /** The domain, and the `users_presence_visibility_check` constraint's twin. */
    public const VALUES = ['everyone', 'nobody'];

    public function handle(int $userId, string $visibility): string
    {
        DB::update(
            'UPDATE users SET presence_visibility = :visibility WHERE id = :id',
            ['visibility' => $visibility, 'id' => $userId],
        );

        return $visibility;
    }
}
