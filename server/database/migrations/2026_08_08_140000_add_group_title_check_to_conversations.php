<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

/*
 * `conversations_dm_has_no_title` already says a DM carries neither a title nor an avatar. Read
 * carefully, it constrains DMs only: `type <> 'dm' OR ...` is trivially satisfied by every
 * `group` row, so a group with `title IS NULL` is legal today. It renders as an unnamed row on
 * every client, forever, and is indistinguishable from a group whose title is legitimately
 * mid-change.
 *
 * The two CHECKs together are the whole rule -- a DM must not have a title, a group must have
 * one -- and neither half is derivable from the other.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement(<<<'SQL'
            ALTER TABLE conversations
                ADD CONSTRAINT conversations_group_has_title
                CHECK (type <> 'group' OR title IS NOT NULL)
        SQL);
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");
        DB::statement('ALTER TABLE conversations DROP CONSTRAINT conversations_group_has_title');
    }
};
