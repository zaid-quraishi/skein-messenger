<?php

declare(strict_types=1);

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE conversations ADD COLUMN disappear_seconds integer NULL');

        DB::statement(<<<'SQL'
            CREATE TABLE message_expiries (
                message_id bigint      PRIMARY KEY REFERENCES messages(id) ON DELETE RESTRICT,
                expires_at timestamptz NOT NULL
            )
        SQL);

        DB::statement('CREATE INDEX message_expiries_due_idx ON message_expiries (expires_at)');
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        Schema::dropIfExists('message_expiries');

        DB::statement('ALTER TABLE conversations DROP COLUMN IF EXISTS disappear_seconds');
    }
};
