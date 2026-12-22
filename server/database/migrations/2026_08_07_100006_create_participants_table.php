<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

/* Read and delivery state are watermark columns here. */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement(<<<'SQL'
            CREATE TABLE participants (
                conversation_id     bigint      NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
                user_id             bigint      NOT NULL REFERENCES users(id)         ON DELETE CASCADE,
                role                varchar(8)  NOT NULL DEFAULT 'member'
                                                CHECK (role IN ('member','admin')),
                joined_at           timestamptz NOT NULL DEFAULT now(),
                left_at             timestamptz     NULL,
                last_read_seq       bigint      NOT NULL DEFAULT 0,
                last_read_at        timestamptz     NULL,
                last_delivered_seq  bigint      NOT NULL DEFAULT 0,
                last_delivered_at   timestamptz     NULL,
                muted_until         timestamptz     NULL,
                pinned              boolean     NOT NULL DEFAULT false,
                folder_id           bigint          NULL,
                updated_at          timestamptz NOT NULL DEFAULT now(),

                PRIMARY KEY (conversation_id, user_id),

                CONSTRAINT participants_read_implies_delivered
                    CHECK (last_delivered_seq >= last_read_seq)
            )
        SQL);

        // The chat list: the user's conversations, pinned group first.
        DB::statement(<<<'SQL'
            CREATE INDEX participants_chat_list_idx
                ON participants (user_id, pinned DESC) WHERE left_at IS NULL
        SQL);

        // The conversation-list delta endpoint: "which of my participations changed since T".
        // How a client learns it was pinned, muted, or added to a conversation on another
        // device or while offline.
        DB::statement('CREATE INDEX participants_delta_idx ON participants (user_id, updated_at)');
    }

    public function down(): void
    {
        Schema::dropIfExists('participants');
    }
};
