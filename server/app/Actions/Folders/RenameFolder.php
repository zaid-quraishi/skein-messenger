<?php

declare(strict_types=1);

namespace App\Actions\Folders;

use App\Exceptions\ApiException;
use App\Support\DisplayNames;
use Illuminate\Support\Facades\DB;

final class RenameFolder
{
    /** @return array{id: int, name: string, position: int} */
    public function handle(int $userId, int $folderId, mixed $name): array
    {
        $trimmed = DisplayNames::normalise($name);

        if (! DisplayNames::isValid($trimmed)) {
            throw ApiException::validation(['name' => ['invalid']]);
        }

        $row = DB::selectOne(<<<'SQL'
            UPDATE folders
               SET name = :name
             WHERE id = :id AND user_id = :uid
            RETURNING id, name, position
        SQL, ['name' => $trimmed, 'id' => $folderId, 'uid' => $userId]);

        if ($row === null) {
            throw ApiException::notFound();
        }

        return [
            'id' => (int) $row->id,
            'name' => (string) $row->name,
            'position' => (int) $row->position,
        ];
    }
}
