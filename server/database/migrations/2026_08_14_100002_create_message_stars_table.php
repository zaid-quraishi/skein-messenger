<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

/*
 * A star is a private mark one user puts on one message. Structurally it is the reactions table
 * with the emoji removed; on the wire it is that table's exact opposite, because a reaction is
 * published to the conversation and a star must be observable by nobody -- not the message's
 * author, not the other participants, not through a count, and not through a re-delivery.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement(<<<'SQL'
            CREATE TABLE message_stars (
                message_id bigint         NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
                user_id    bigint         NOT NULL REFERENCES users(id)    ON DELETE CASCADE,
                created_at timestamptz(3) NOT NULL DEFAULT now(),

                PRIMARY KEY (message_id, user_id)
            )
        SQL);

        DB::statement('CREATE INDEX message_stars_user_idx ON message_stars (user_id, message_id DESC)');
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        Schema::dropIfExists('message_stars');
    }
};
