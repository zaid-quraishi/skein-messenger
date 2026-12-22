<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE attachments ADD COLUMN animated boolean NOT NULL DEFAULT false');
        DB::statement('ALTER TABLE attachments ADD COLUMN borderless boolean NOT NULL DEFAULT false');

        DB::statement(<<<'SQL'
            ALTER TABLE attachments ADD CONSTRAINT attachments_visual_only_flags
                CHECK (kind = 'image' OR (NOT animated AND NOT borderless))
        SQL);
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE attachments DROP CONSTRAINT IF EXISTS attachments_visual_only_flags');
        DB::statement('ALTER TABLE attachments DROP COLUMN IF EXISTS borderless');
        DB::statement('ALTER TABLE attachments DROP COLUMN IF EXISTS animated');
    }
};
