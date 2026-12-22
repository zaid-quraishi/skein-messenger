<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

/*
 * About text is a sentence a user writes about themselves, rendered beneath their name. It is a
 * COLUMN because being a field of `users` is what makes it carried, cached and propagated by
 * every path that already carries the user: `FetchConversationDelta`'s condition (3) returns
 * every referenced user whose `updated_at` moved past the cursor, so this field reaches a
 * user's other devices and their correspondents with NO new frame, NO fan-out job and NO new
 * cursor -- exactly as a display name and an avatar already do. A table of its own would have
 * bought a second store, a second read and a second shape for a user, and none of them would
 * have carried it any further.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE users ADD COLUMN about varchar(140) NULL');
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE users DROP COLUMN IF EXISTS about');
    }
};
