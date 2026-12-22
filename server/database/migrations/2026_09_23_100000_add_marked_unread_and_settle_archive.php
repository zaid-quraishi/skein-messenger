<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE participants ADD COLUMN marked_unread boolean NOT NULL DEFAULT false');

        DB::statement(<<<'SQL'
            UPDATE participants p
               SET archived_at = NULL,
                   updated_at  = now()
              FROM conversations c
             WHERE c.id = p.conversation_id
               AND p.archived_at IS NOT NULL
               AND c.last_message_at > p.archived_at
        SQL);
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE participants DROP COLUMN IF EXISTS marked_unread');
    }
};
