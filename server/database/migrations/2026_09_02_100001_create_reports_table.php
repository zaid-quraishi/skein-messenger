<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement(<<<'SQL'
            CREATE TABLE reports (
                id               bigint         GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                reporter_id      bigint         NOT NULL REFERENCES users(id)         ON DELETE CASCADE,
                reported_user_id bigint         NOT NULL REFERENCES users(id)         ON DELETE CASCADE,
                conversation_id  bigint             NULL REFERENCES conversations(id) ON DELETE SET NULL,
                message_id       bigint             NULL REFERENCES messages(id)      ON DELETE SET NULL,
                reason           varchar(16)    NOT NULL,
                note             text               NULL,
                created_at       timestamptz(3) NOT NULL DEFAULT now(),

                CONSTRAINT reports_reason_check CHECK (reason IN ('spam', 'harassment', 'other')),
                CONSTRAINT reports_note_length CHECK (note IS NULL OR char_length(note) <= 500),
                CONSTRAINT reports_not_self CHECK (reporter_id <> reported_user_id)
            )
        SQL);

        DB::statement('CREATE INDEX reports_created_idx ON reports (created_at DESC)');

        DB::statement('CREATE INDEX reports_reported_idx ON reports (reported_user_id, created_at DESC)');
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        Schema::dropIfExists('reports');
    }
};
