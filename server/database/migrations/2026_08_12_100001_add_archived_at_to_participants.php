<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

/*
 * Archive is derived on every read and stored nowhere:
 *
 *     archived  <=>  p.archived_at IS NOT NULL AND c.last_message_at <= p.archived_at
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE participants ADD COLUMN archived_at timestamptz(3) NULL');
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE participants DROP COLUMN IF EXISTS archived_at');
    }
};
