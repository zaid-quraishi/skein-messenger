<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

/*
 * `accepted_at IS NULL` on a participant row is the whole message-request gate: while it holds,
 * that user has not agreed to this conversation, so no push wakes them for it, it is served to
 * them as a request rather than a chat, it is out of their badge, and the other party learns
 * nothing about them through presence, receipts, typing or stories.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE participants ADD COLUMN accepted_at timestamptz NULL');

        DB::statement('UPDATE participants SET accepted_at = joined_at');

        // Added after the backfill so the default governs only rows written from here on, and
        // the history above keeps its own joining instant.
        DB::statement('ALTER TABLE participants ALTER COLUMN accepted_at SET DEFAULT now()');
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE participants DROP COLUMN IF EXISTS accepted_at');
    }
};
