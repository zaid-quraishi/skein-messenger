<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

/*
 * The pairing session: how a browser becomes a device without ever seeing the account's email
 * or its login code.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement(<<<'SQL'
            CREATE TABLE pairing_codes (
                code_hash      bytea       PRIMARY KEY,
                secret_hash    bytea       NOT NULL,
                device_name    varchar(64) NOT NULL,
                expires_at     timestamptz NOT NULL,
                attempts_left  smallint    NOT NULL,
                device_id      bigint          NULL REFERENCES devices(id) ON DELETE CASCADE,
                confirmed_at   timestamptz     NULL,
                consumed_at    timestamptz     NULL,
                created_at     timestamptz NOT NULL DEFAULT now()
            )
        SQL);

        // Collection is addressed by the SECRET and never by the code, so this is the index
        // the collect path probes. UNIQUE because two sessions sharing one secret would make
        // "the token goes to the session that started the pairing or to nobody" a matter of
        // luck.
        DB::statement('CREATE UNIQUE INDEX pairing_codes_secret_unique ON pairing_codes (secret_hash)');

        // The pruner's index, matching `auth_codes_expiry_idx`.
        DB::statement('CREATE INDEX pairing_codes_expiry_idx ON pairing_codes (expires_at)');
    }

    public function down(): void
    {
        Schema::dropIfExists('pairing_codes');
    }
};
