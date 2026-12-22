<?php

declare(strict_types=1);

namespace App\Actions\Folders;

use Illuminate\Support\Facades\DB;

/**
 * Reorder the acting user's folders.
 *
 * ```sql
 * UPDATE folders f
 *    SET position = v.position
 *   FROM (SELECT * FROM unnest(CAST(:ids AS bigint[])) WITH ORDINALITY AS t(id, position)) v
 *  WHERE f.id = v.id AND f.user_id = :me
 *
 * ```
 */
final class ReorderFolders
{
    /**
     * @param  list<int>  $ids  the desired order; ids the caller does not own are ignored
     * @return list<array{id: int, name: string, position: int}> the caller's whole strip, in order
     */
    public function handle(int $userId, array $ids): array
    {
        if ($ids !== []) {
            // A Postgres array literal built from values already cast to int by the
            // controller's validation, so there is nothing here to inject.
            DB::update(<<<'SQL'
                UPDATE folders f
                   SET position = v.position
                  FROM (SELECT * FROM unnest(CAST(:ids AS bigint[])) WITH ORDINALITY AS t(id, position)) v
                 WHERE f.id = v.id AND f.user_id = :me
            SQL, ['ids' => '{'.implode(',', $ids).'}', 'me' => $userId]);
        }

        return $this->strip($userId);
    }

    /**
     * The caller's folders in `(position, id)` order -- the same order the tab strip and the
     * delta's always-included array take, served as an index-only scan by `folders_user_idx
     * (user_id, position, id)`.
     *
     * @return list<array{id: int, name: string, position: int}>
     */
    public function strip(int $userId): array
    {
        return array_map(fn (object $row) => [
            'id' => (int) $row->id,
            'name' => (string) $row->name,
            'position' => (int) $row->position,
        ], DB::select(
            'SELECT id, name, position FROM folders WHERE user_id = :uid ORDER BY position, id',
            ['uid' => $userId],
        ));
    }
}
