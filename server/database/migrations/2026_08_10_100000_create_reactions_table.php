<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

/*
 * The REACTIONS TABLE -- the one-per-user rule, held by the storage engine rather than by a
 * convention the action follows.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement(<<<'SQL'
            CREATE TABLE reactions (
                message_id bigint         NOT NULL REFERENCES messages(id) ON DELETE RESTRICT,
                user_id    bigint         NOT NULL REFERENCES users(id)    ON DELETE RESTRICT,
                emoji      text           NOT NULL,
                created_at timestamptz(3) NOT NULL DEFAULT now(),

                PRIMARY KEY (message_id, user_id),

                CONSTRAINT reactions_emoji_bounded
                    CHECK (octet_length(emoji) BETWEEN 1 AND 64)
            )
        SQL);
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        Schema::dropIfExists('reactions');
    }
};
