<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        DB::statement(<<<'SQL'
            CREATE TABLE auth_codes (
                email          varchar(254) PRIMARY KEY,
                code_hash      bytea            NULL,
                expires_at     timestamptz      NULL,
                attempts_left  smallint     NOT NULL DEFAULT 5,
                locked_until   timestamptz      NULL,
                issued_at      timestamptz      NULL,
                consumed_at    timestamptz      NULL,
                updated_at     timestamptz  NOT NULL DEFAULT now()
            )
        SQL);

        DB::statement('CREATE INDEX auth_codes_expiry_idx ON auth_codes (expires_at)');
    }

    public function down(): void
    {
        Schema::dropIfExists('auth_codes');
    }
};
