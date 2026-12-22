<?php

declare(strict_types=1);

namespace App\Models;

use Illuminate\Database\Eloquent\Model;

/**
 * A user's chat-list tab. Four columns and nothing else -- see
 * `2026_08_12_100000_create_folders_table.php` for the five things the table deliberately does
 * not have.
 *
 * @property int $id
 * @property int $user_id
 * @property string $name 1-50 code points, validated by App\Support\DisplayNames
 * @property int $position sort key, `id` is the tie-break; duplicates are legal
 */
class Folder extends Model
{
    /**
     * The table has no `created_at` and no `updated_at`: the identity primary key is already
     * monotone with insertion, and an `updated_at` would be a sync cursor for a payload that
     * has no cursor -- the conversation delta sends the whole folders array on every page.
     * Without this Eloquent writes two columns that do not exist on every save.
     */
    public $timestamps = false;

    protected $fillable = [
        'user_id',
        'name',
        'position',
    ];

    protected function casts(): array
    {
        return [
            'user_id' => 'integer',
            'position' => 'integer',
        ];
    }
}
