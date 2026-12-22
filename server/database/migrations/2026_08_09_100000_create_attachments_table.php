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
            CREATE TABLE attachments (
                id            bigint         GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                message_id    bigint             NULL REFERENCES messages(id) ON DELETE RESTRICT,
                uploader_id   bigint         NOT NULL REFERENCES users(id)    ON DELETE RESTRICT,
                upload_key    uuid           NOT NULL,
                kind          varchar(8)     NOT NULL
                                             CHECK (kind IN ('image','video','document','voice')),
                storage_key   varchar(80)        NULL,
                thumb_key     varchar(80)        NULL,
                mime          varchar(96)    NOT NULL,
                size          bigint         NOT NULL CHECK (size > 0),
                width         integer            NULL CHECK (width  > 0),
                height        integer            NULL CHECK (height > 0),
                duration_ms   integer            NULL CHECK (duration_ms > 0),
                blurhash      varchar(64)        NULL,
                evicted_at    timestamptz(3)     NULL,
                created_at    timestamptz(3) NOT NULL DEFAULT now(),

                CONSTRAINT attachments_evicted_has_no_key
                    CHECK ((evicted_at IS NULL) = (storage_key IS NOT NULL)),
                CONSTRAINT attachments_visual_has_dimensions
                    CHECK (kind NOT IN ('image','video') OR (width IS NOT NULL AND height IS NOT NULL)),
                CONSTRAINT attachments_timed_has_duration
                    CHECK (kind NOT IN ('voice','video') OR duration_ms IS NOT NULL)
            )
        SQL);

        /*
         * UPLOAD IDEMPOTENCY, and the enforcement rather than the probe.
         *
         * The upload path probes `(uploader_id, upload_key)` before it processes bytes, but the
         * probe is only an optimisation -- two devices of one user retrying the same upload
         * simultaneously both pass it. This index is what makes exactly one of them win: the
         * loser takes a 23505, re-reads the winner and returns the winner's body. That is the
         * difference between one file on disk and two, charged against a fixed budget that
         * evicts other people's photographs to make room.
         */
        DB::statement(<<<'SQL'
            CREATE UNIQUE INDEX attachments_upload_key_unique
                ON attachments (uploader_id, upload_key)
        SQL);

        DB::statement(<<<'SQL'
            CREATE INDEX attachments_live_idx
                ON attachments (created_at) INCLUDE (size) WHERE storage_key IS NOT NULL
        SQL);

        /*
         * The orphan sweep's "unbound past its TTL" scan, and the serialiser's `WHERE
         * message_id = ANY(:ids)` join -- one per sync batch, never one per row.
         */
        DB::statement('CREATE INDEX attachments_message_idx ON attachments (message_id)');

    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        Schema::dropIfExists('attachments');
    }
};
