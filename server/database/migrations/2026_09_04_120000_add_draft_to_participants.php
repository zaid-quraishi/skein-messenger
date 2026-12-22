<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

/*
 * A draft is per-user state about one conversation, which is what `participants` already is.
 * `pinned`, `muted_until`, `folder_id` and `archived_at` all ride this row and reach a user's
 * other devices through `participants.updated_at` -- condition (1) of the conversation delta --
 * so a draft needs no new table, no new index, no new cursor and no new feed. It is the fifth
 * member of a block that already exists.
 *
 * `draft_updated_at` IS `timestamptz(3)`, NOT `timestamptz`.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE participants ADD COLUMN draft text NULL');
        DB::statement('ALTER TABLE participants ADD COLUMN draft_updated_at timestamptz(3) NULL');
        DB::statement('ALTER TABLE participants ADD COLUMN draft_cleared_at timestamptz(3) NULL');
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE participants DROP COLUMN IF EXISTS draft');
        DB::statement('ALTER TABLE participants DROP COLUMN IF EXISTS draft_updated_at');
        DB::statement('ALTER TABLE participants DROP COLUMN IF EXISTS draft_cleared_at');
    }
};
