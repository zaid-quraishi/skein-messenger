<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

return new class extends Migration
{
    // Outside the migration transaction -- required for CONCURRENTLY to be legal at all.
    // Laravel wraps a migration in a transaction by default and Postgres rejects CREATE INDEX
    // CONCURRENTLY inside any transaction, full stop.
    public $withinTransaction = false;

    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement(<<<'SQL'
            CREATE INDEX CONCURRENTLY IF NOT EXISTS messages_body_search_idx
                ON messages USING gin (to_tsvector('simple', body))
        SQL);
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        // CONCURRENTLY on the way down too: a rollback that takes an ACCESS EXCLUSIVE lock on
        // `messages` is the same outage as a migration that does, arriving at the worse
        // moment.
        DB::statement('DROP INDEX CONCURRENTLY IF EXISTS messages_body_search_idx');
    }
};
