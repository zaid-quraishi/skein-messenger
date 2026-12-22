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

        DB::statement(<<<'SQL'
            CREATE TABLE message_pins (
                message_id      bigint         PRIMARY KEY REFERENCES messages(id)      ON DELETE RESTRICT,
                conversation_id bigint         NOT NULL    REFERENCES conversations(id) ON DELETE CASCADE,
                pinned_by       bigint         NOT NULL    REFERENCES users(id)         ON DELETE RESTRICT,
                pinned_at       timestamptz(3) NOT NULL DEFAULT now()
            )
        SQL);

        // "The pins of this conversation, newest first" — the pin bar's one read.
        DB::statement('CREATE INDEX message_pins_conversation_idx ON message_pins (conversation_id, pinned_at DESC)');
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        Schema::dropIfExists('message_pins');
    }
};
