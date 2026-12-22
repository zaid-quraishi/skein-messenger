<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE users ADD COLUMN consented_at timestamptz(3) NULL');
        DB::statement('ALTER TABLE users ADD COLUMN consent_version smallint NULL');
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE users DROP COLUMN IF EXISTS consented_at');
        DB::statement('ALTER TABLE users DROP COLUMN IF EXISTS consent_version');
    }
};
