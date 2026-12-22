<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

return new class extends Migration
{
    public function up(): void
    {
        DB::statement(<<<'SQL'
            ALTER TABLE messages
                ALTER COLUMN created_at TYPE timestamptz(3),
                ALTER COLUMN edited_at  TYPE timestamptz(3),
                ALTER COLUMN deleted_at TYPE timestamptz(3)
        SQL);

        DB::statement('ALTER TABLE conversations ALTER COLUMN last_message_at TYPE timestamptz(3)');
    }

    /**
     * Widening the columns back restores the type but NOT the discarded digits: every
     * already-stored value stays on its millisecond boundary. The rollback is therefore only
     * good for re-running `up()`, which is all it is for.
     */
    public function down(): void
    {
        DB::statement(<<<'SQL'
            ALTER TABLE messages
                ALTER COLUMN created_at TYPE timestamptz,
                ALTER COLUMN edited_at  TYPE timestamptz,
                ALTER COLUMN deleted_at TYPE timestamptz
        SQL);

        DB::statement('ALTER TABLE conversations ALTER COLUMN last_message_at TYPE timestamptz');
    }
};
