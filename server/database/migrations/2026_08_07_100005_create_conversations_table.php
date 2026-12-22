<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

/*
 * last_seq display ordering. Advances on message INSERT only. A message's seq never changes,
 * for any reason, ever. last_rev change detection. Advances on INSERT, EDIT and DELETE. A
 * message's rev is rewritten on every mutation of that row.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement(<<<'SQL'
            CREATE TABLE conversations (
                id                      bigint       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                type                    varchar(8)   NOT NULL CHECK (type IN ('dm','group')),
                title                   varchar(120)     NULL,
                avatar_url              text             NULL,
                created_by              bigint           NULL REFERENCES users(id) ON DELETE SET NULL,
                last_seq                bigint       NOT NULL DEFAULT 0,
                last_rev                bigint       NOT NULL DEFAULT 0,
                last_message_at         timestamptz  NOT NULL,
                last_message_preview    varchar(220)     NULL,
                last_message_sender_id  bigint           NULL REFERENCES users(id) ON DELETE SET NULL,
                dm_lo_user_id           bigint           NULL REFERENCES users(id) ON DELETE RESTRICT,
                dm_hi_user_id           bigint           NULL REFERENCES users(id) ON DELETE RESTRICT,
                created_at              timestamptz  NOT NULL DEFAULT now(),
                updated_at              timestamptz  NOT NULL DEFAULT now(),

                CONSTRAINT conversations_dm_has_pair
                    CHECK ((type = 'dm') = (dm_lo_user_id IS NOT NULL AND dm_hi_user_id IS NOT NULL)),
                CONSTRAINT conversations_dm_pair_ordered
                    CHECK (dm_lo_user_id IS NULL OR dm_lo_user_id <= dm_hi_user_id),
                CONSTRAINT conversations_dm_has_no_title
                    CHECK (type <> 'dm' OR (title IS NULL AND avatar_url IS NULL)),
                CONSTRAINT conversations_counters_non_negative
                    CHECK (last_seq >= 0 AND last_rev >= last_seq)
            )
        SQL);

        // The ON CONFLICT inference target for race-free find-or-create of a DM and of Saved
        // Messages.
        DB::statement(<<<'SQL'
            CREATE UNIQUE INDEX conversations_dm_pair_unique
                ON conversations (dm_lo_user_id, dm_hi_user_id)
                WHERE dm_lo_user_id IS NOT NULL
        SQL);

    }

    public function down(): void
    {
        Schema::dropIfExists('conversations');
    }
};
