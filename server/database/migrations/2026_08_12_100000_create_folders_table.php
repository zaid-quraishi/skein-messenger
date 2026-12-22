<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement(<<<'SQL'
            CREATE TABLE folders (
                id       bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                user_id  bigint      NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                name     varchar(50) NOT NULL,
                position integer     NOT NULL DEFAULT 0
            )
        SQL);

        DB::statement('CREATE INDEX folders_user_idx ON folders (user_id, position, id)');

        DB::statement(<<<'SQL'
            ALTER TABLE participants
                ADD CONSTRAINT participants_folder_id_fkey
                FOREIGN KEY (folder_id) REFERENCES folders(id) ON DELETE SET NULL
        SQL);
    }

    /**
     * The constraint, then the index, then the table -- the exact inverse of `up()`. Dropping
     * `folders` first would take the constraint with it by dependency, which works but hides
     * the ordering; naming each drop keeps the rollback readable against the forward migration
     * it undoes.
     */
    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE participants DROP CONSTRAINT IF EXISTS participants_folder_id_fkey');

        DB::statement('DROP INDEX IF EXISTS folders_user_idx');

        Schema::dropIfExists('folders');
    }
};
