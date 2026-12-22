<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

/*
 * `conversations` gains the group door and the group rules; `users` gains the two personal
 * privacy facts.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE conversations ADD COLUMN invite_code varchar(32) NULL');
        DB::statement('ALTER TABLE conversations ADD COLUMN members_can_send boolean NOT NULL DEFAULT true');
        DB::statement('ALTER TABLE conversations ADD COLUMN members_can_edit_info boolean NOT NULL DEFAULT false');
        DB::statement('ALTER TABLE conversations ADD COLUMN description varchar(2048) NULL');

        DB::statement(<<<'SQL'
            ALTER TABLE conversations ADD CONSTRAINT conversations_dm_has_no_description
                CHECK (type <> 'dm' OR description IS NULL)
        SQL);

        DB::statement(<<<'SQL'
            CREATE UNIQUE INDEX conversations_invite_code_unique
                ON conversations (invite_code) WHERE invite_code IS NOT NULL
        SQL);

        DB::statement('ALTER TABLE users ADD COLUMN read_receipts boolean NOT NULL DEFAULT true');
        DB::statement('ALTER TABLE users ADD COLUMN pin_hash varchar(255) NULL');
        DB::statement('ALTER TABLE users ADD COLUMN pin_attempts_left smallint NOT NULL DEFAULT 5');
        DB::statement('ALTER TABLE users ADD COLUMN pin_locked_until timestamptz NULL');
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('DROP INDEX IF EXISTS conversations_invite_code_unique');
        DB::statement('ALTER TABLE conversations DROP CONSTRAINT IF EXISTS conversations_dm_has_no_description');
        DB::statement('ALTER TABLE conversations DROP COLUMN IF EXISTS invite_code');
        DB::statement('ALTER TABLE conversations DROP COLUMN IF EXISTS members_can_send');
        DB::statement('ALTER TABLE conversations DROP COLUMN IF EXISTS members_can_edit_info');
        DB::statement('ALTER TABLE conversations DROP COLUMN IF EXISTS description');

        DB::statement('ALTER TABLE users DROP COLUMN IF EXISTS read_receipts');
        DB::statement('ALTER TABLE users DROP COLUMN IF EXISTS pin_hash');
        DB::statement('ALTER TABLE users DROP COLUMN IF EXISTS pin_attempts_left');
        DB::statement('ALTER TABLE users DROP COLUMN IF EXISTS pin_locked_until');
    }
};
