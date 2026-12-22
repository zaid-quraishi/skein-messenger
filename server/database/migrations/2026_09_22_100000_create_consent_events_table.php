<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

/*
 * `users.consented_at` and `users.consent_version` hold the CURRENT state and stay exactly as
 * they are -- `User::owesConsent()` reads them and nothing about that contract moves. What they
 * cannot hold is history.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement(<<<'SQL'
            CREATE TABLE consent_events (
                id           bigint         GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                user_id      bigint         NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                version      smallint       NOT NULL,
                source       varchar(16)    NOT NULL
                    CHECK (source IN ('sign_in', 'notice', 'legacy_screen')),
                device_id    bigint             NULL REFERENCES devices(id) ON DELETE SET NULL,
                recorded_at  timestamptz(3) NOT NULL
            )
        SQL);

        DB::statement('CREATE INDEX consent_events_user_idx ON consent_events (user_id, recorded_at)');

        // Every agreement already on record goes into the log before anything can overwrite it.
        DB::statement(<<<'SQL'
            INSERT INTO consent_events (user_id, version, source, device_id, recorded_at)
            SELECT id, consent_version, 'legacy_screen', NULL, consented_at
              FROM users
             WHERE consent_version IS NOT NULL
               AND consented_at IS NOT NULL
        SQL);
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('DROP TABLE IF EXISTS consent_events');
    }
};
