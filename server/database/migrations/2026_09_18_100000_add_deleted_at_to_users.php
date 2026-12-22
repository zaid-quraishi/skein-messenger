<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE users ADD COLUMN deleted_at timestamptz NULL');
        DB::statement('ALTER TABLE users ALTER COLUMN email DROP NOT NULL');

        DB::statement('ALTER TABLE users DROP CONSTRAINT users_profile_complete_together');
        DB::statement(<<<'SQL'
            ALTER TABLE users ADD CONSTRAINT users_profile_complete_together
                CHECK (deleted_at IS NOT NULL OR (username IS NULL) = (display_name IS NULL))
        SQL);

        DB::statement('CREATE INDEX users_deleted_idx ON users (deleted_at) WHERE deleted_at IS NOT NULL');
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        $deleted = (int) DB::selectOne('SELECT count(*) AS c FROM users WHERE deleted_at IS NOT NULL')->c;

        if ($deleted > 0) {
            throw new RuntimeException(
                "Cannot roll back add_deleted_at_to_users: {$deleted} account(s) are already deleted, ".
                'and their email cannot be restored from nothing. Restoring NOT NULL on `email` now '.
                'would leave rows that already violate it.',
            );
        }

        DB::statement('DROP INDEX IF EXISTS users_deleted_idx');

        DB::statement('ALTER TABLE users DROP CONSTRAINT IF EXISTS users_profile_complete_together');
        DB::statement(<<<'SQL'
            ALTER TABLE users ADD CONSTRAINT users_profile_complete_together
                CHECK ((username IS NULL) = (display_name IS NULL))
        SQL);

        DB::statement('ALTER TABLE users ALTER COLUMN email SET NOT NULL');
        DB::statement('ALTER TABLE users DROP COLUMN IF EXISTS deleted_at');
    }
};
