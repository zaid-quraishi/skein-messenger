<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        DB::statement(<<<'SQL'
            CREATE TABLE devices (
                id                   bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                user_id              bigint      NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                name                 varchar(64) NOT NULL,
                platform             varchar(16) NOT NULL CHECK (platform IN ('android','web')),
                push_token           text            NULL,
                socket_connected_at  timestamptz     NULL,
                last_seen_at         timestamptz NOT NULL,
                revoked_at           timestamptz     NULL,
                created_at           timestamptz NOT NULL DEFAULT now(),
                updated_at           timestamptz NOT NULL DEFAULT now(),

                CONSTRAINT devices_revoked_has_no_push_token
                    CHECK (revoked_at IS NULL OR push_token IS NULL)
            )
        SQL);

        // Fan-out target enumeration for the push decision.
        DB::statement('CREATE INDEX devices_user_active_idx ON devices (user_id) WHERE revoked_at IS NULL');

        // At most one live device per FCM token.
        DB::statement('CREATE UNIQUE INDEX devices_push_token_unique ON devices (push_token) WHERE push_token IS NOT NULL');

        // Device listing in its required order (last-seen desc, created desc).
        DB::statement(<<<'SQL'
            CREATE INDEX devices_user_listing_idx
                ON devices (user_id, last_seen_at DESC, created_at DESC) WHERE revoked_at IS NULL
        SQL);
    }

    public function down(): void
    {
        Schema::dropIfExists('devices');
    }
};
