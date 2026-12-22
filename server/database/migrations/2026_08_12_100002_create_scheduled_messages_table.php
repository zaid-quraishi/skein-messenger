<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

/*
 * A scheduled message is NOT a message until it is promoted, and this table is the type system
 * saying so. The parked row has no `seq`, no `rev`, no row in the conversation's spine, and no
 * representation in `/sync`, in `MessageSerialiser`, in `FetchMessageDelta`, in the contiguity
 * check or in `assertConverged`. The single place the two worlds touch is
 * `SendMessage::handle()`, called by the promoter with a `SendMessageData` reconstructed from a
 * row of this table.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement(<<<'SQL'
            CREATE TABLE scheduled_messages (
                id                bigint         GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                conversation_id   bigint         NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
                sender_id         bigint         NOT NULL REFERENCES users(id)         ON DELETE CASCADE,
                sender_device_id  bigint             NULL REFERENCES devices(id)       ON DELETE SET NULL,
                client_id         uuid           NOT NULL,
                type              varchar(8)     NOT NULL DEFAULT 'text'
                                                 CHECK (type IN ('text','media','voice')),
                body              text               NULL,
                parent_message_id bigint             NULL REFERENCES messages(id) ON DELETE SET NULL,
                scheduled_at      timestamptz(3) NOT NULL,
                canceled_at       timestamptz(3)     NULL,
                promoted_at       timestamptz(3)     NULL,
                created_at        timestamptz(3) NOT NULL DEFAULT now(),

                CONSTRAINT scheduled_messages_sender_client_unique UNIQUE (sender_id, client_id)
            )
        SQL);

        DB::statement(<<<'SQL'
            CREATE INDEX scheduled_messages_due_idx ON scheduled_messages (scheduled_at)
                WHERE canceled_at IS NULL AND promoted_at IS NULL
        SQL);

        DB::statement(<<<'SQL'
            CREATE INDEX scheduled_messages_pending_idx
                ON scheduled_messages (sender_id, conversation_id, scheduled_at)
                WHERE canceled_at IS NULL AND promoted_at IS NULL
        SQL);
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        Schema::dropIfExists('scheduled_messages');
    }
};
