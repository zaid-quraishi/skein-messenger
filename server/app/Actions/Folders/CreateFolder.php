<?php

declare(strict_types=1);

namespace App\Actions\Folders;

use App\Exceptions\ApiException;
use App\Support\DisplayNames;
use Illuminate\Support\Facades\DB;

/** Create one folder for the acting user. */
final class CreateFolder
{
    /** @return array{id: int, name: string, position: int} */
    public function handle(int $userId, mixed $name): array
    {
        $trimmed = DisplayNames::normalise($name);

        if (! DisplayNames::isValid($trimmed)) {
            throw ApiException::validation(['name' => ['invalid']]);
        }

        $held = (int) DB::scalar('SELECT count(*) FROM folders WHERE user_id = :uid', ['uid' => $userId]);

        if ($held >= (int) config('skein.folders.max')) {
            throw ApiException::validation(['name' => ['too_many']]);
        }

        $row = DB::selectOne(<<<'SQL'
            INSERT INTO folders (user_id, name, position)
            SELECT :uid, :name, COALESCE(MAX(f.position), 0) + 1
              FROM folders f
             WHERE f.user_id = :uid2
            RETURNING id, name, position
        SQL, ['uid' => $userId, 'name' => $trimmed, 'uid2' => $userId]);

        return [
            'id' => (int) $row->id,
            'name' => (string) $row->name,
            'position' => (int) $row->position,
        ];
    }
}
