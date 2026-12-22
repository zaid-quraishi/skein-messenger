<?php

declare(strict_types=1);

namespace App\Actions\Folders;

use App\Exceptions\ApiException;
use Illuminate\Support\Facades\DB;

/**
 * Delete one folder.
 *
 * One statement, and `ON DELETE SET NULL` does the rest. There is no application sweep over
 * `participants` and no "are you sure, N conversations are filed here" round trip on the
 * server: the constraint `participants_folder_id_fkey ... ON DELETE SET NULL` clears every
 * reference as part of this delete, inside the same transaction, enforced by the storage engine
 * rather than by a pass someone has to remember to write. The client can count "N conversations
 * are filed here" from the store it already holds and ask locally.
 */
final class DeleteFolder
{
    public function handle(int $userId, int $folderId): void
    {
        $deleted = DB::delete(
            'DELETE FROM folders WHERE id = :id AND user_id = :uid',
            ['id' => $folderId, 'uid' => $userId],
        );

        if ($deleted === 0) {
            throw ApiException::notFound();
        }
    }
}
