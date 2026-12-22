<?php

declare(strict_types=1);

use App\Actions\Conversations\SetGroupAvatar;
use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

return new class extends Migration
{
    public function up(): void
    {
        $rows = DB::select("SELECT id, avatar_url FROM conversations WHERE type = 'group' AND avatar_url IS NOT NULL");

        foreach ($rows as $row) {
            if (! SetGroupAvatar::isMinted((string) $row->avatar_url)) {
                DB::update(
                    'UPDATE conversations SET avatar_url = NULL, updated_at = now() WHERE id = :id',
                    ['id' => (int) $row->id],
                );
            }
        }
    }

    public function down(): void {}
};
