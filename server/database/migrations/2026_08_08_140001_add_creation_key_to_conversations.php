<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

/*
 * The CREATION KEY -- one column and one partial unique index that make group creation
 * idempotent under retry.
 *
 * A DM is idempotent for free: `conversations_dm_pair_unique` gives find-or-create an ON
 * CONFLICT inference target, so a lost response costs a second request and nothing else.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE conversations ADD COLUMN creation_key varchar(64) NULL');

        DB::statement(<<<'SQL'
            CREATE UNIQUE INDEX conversations_creation_key_unique
                ON conversations (created_by, creation_key)
                WHERE creation_key IS NOT NULL
        SQL);
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        // The index is dropped by the column drop, but naming it keeps the rollback readable
        // and independent of that implicit behaviour.
        DB::statement('DROP INDEX IF EXISTS conversations_creation_key_unique');
        DB::statement('ALTER TABLE conversations DROP COLUMN creation_key');
    }
};
