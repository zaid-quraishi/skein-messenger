<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

return new class extends Migration
{
    public function up(): void
    {
        DB::statement(<<<'SQL'
            ALTER TABLE calls
              ADD COLUMN kind varchar(5) NOT NULL DEFAULT 'voice'
                  CHECK (kind IN ('voice','video'))
        SQL);
    }

    public function down(): void
    {
        DB::statement('ALTER TABLE calls DROP COLUMN IF EXISTS kind');
    }
};
