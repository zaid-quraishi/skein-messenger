<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

/*
 * Presence itself needs no storage: `devices.last_seen_at` has carried it since the first
 * migration and `App\Support\Presence` already thresholds it to route every fan-out in the
 * product. What was missing is a rule about who may LOOK, and this column is the user's half of
 * that rule.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement("ALTER TABLE users ADD COLUMN presence_visibility varchar(16) NOT NULL DEFAULT 'everyone'");

        DB::statement(<<<'SQL'
            ALTER TABLE users ADD CONSTRAINT users_presence_visibility_check
                CHECK (presence_visibility IN ('everyone','nobody'))
        SQL);
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE users DROP CONSTRAINT IF EXISTS users_presence_visibility_check');

        DB::statement('ALTER TABLE users DROP COLUMN IF EXISTS presence_visibility');
    }
};
