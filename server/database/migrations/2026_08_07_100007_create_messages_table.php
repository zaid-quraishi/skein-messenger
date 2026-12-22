<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

/*
 * `seq` and `rev` are plain bigint columns assigned by the application from the conversation's
 * locked counters. They are not identity columns and there is no sequence behind them: a
 * rolled-back send must give both numbers back.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement(<<<'SQL'
            CREATE TABLE messages (
                id                 bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                conversation_id    bigint      NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
                sender_id          bigint          NULL REFERENCES users(id)    ON DELETE RESTRICT,
                sender_device_id   bigint          NULL REFERENCES devices(id)  ON DELETE SET NULL,
                client_id          uuid            NULL,
                parent_message_id  bigint          NULL REFERENCES messages(id) ON DELETE SET NULL,
                seq                bigint      NOT NULL,
                rev                bigint      NOT NULL,
                type               varchar(8)  NOT NULL DEFAULT 'text'
                                               CHECK (type IN ('text','media','voice','call','system')),
                body               text            NULL,
                created_at         timestamptz NOT NULL DEFAULT now(),
                edited_at          timestamptz     NULL,
                deleted_at         timestamptz     NULL,

                CONSTRAINT messages_counters_positive CHECK (seq > 0 AND rev >= seq),
                CONSTRAINT messages_user_message_is_attributed
                    CHECK (type = 'system' OR (sender_id IS NOT NULL AND client_id IS NOT NULL)),
                CONSTRAINT messages_system_is_unattributed
                    CHECK (type <> 'system' OR (client_id IS NULL AND sender_device_id IS NULL)),
                CONSTRAINT messages_deleted_has_no_body
                    CHECK (deleted_at IS NULL OR body IS NULL)
            )
        SQL);

        /*
         * Display ordering and range reads, plus a correctness assertion held by the storage
         * engine: two messages can never occupy one display slot. If seq allocation ever
         * races, the second INSERT raises 23505 rather than silently corrupting order.
         */
        DB::statement('CREATE UNIQUE INDEX messages_conversation_seq_unique ON messages (conversation_id, seq)');

        /*
         * THE delta-sync access path. `WHERE conversation_id = ? AND rev > ? ORDER BY rev
         * LIMIT n+1` is a pure forward range scan returning inserts, edits and deletes in one
         * stream -- which is why sync cost is proportional to what the client is missing and
         * never to conversation size.
         */
        DB::statement('CREATE UNIQUE INDEX messages_conversation_rev_unique ON messages (conversation_id, rev)');

        /*
         * Send idempotency. Serves the pre-transaction dedupe probe and -- the part that
         * matters -- is the backstop when two retries of the same client_id are in flight
         * simultaneously and both pass the probe: exactly one insert can succeed. Partial on
         * client_id IS NOT NULL so server-authored system messages never enter it. Scoped to
         * sender_id so one user's choice of client_id can never deny another user a send.
         */
        DB::statement(<<<'SQL'
            CREATE UNIQUE INDEX messages_sender_client_unique
                ON messages (sender_id, client_id) WHERE client_id IS NOT NULL
        SQL);
    }

    public function down(): void
    {
        Schema::dropIfExists('messages');
    }
};
