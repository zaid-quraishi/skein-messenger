<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        DB::statement(<<<'SQL'
            CREATE TABLE auth_events (
                id         bigint       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                email      varchar(254) NOT NULL,
                ip         inet             NULL,
                outcome    varchar(24)  NOT NULL,
                user_agent varchar(255)     NULL,
                created_at timestamptz  NOT NULL DEFAULT now()
            )
        SQL);

        DB::statement('CREATE INDEX auth_events_email_idx ON auth_events (email, created_at DESC)');
        DB::statement('CREATE INDEX auth_events_ip_idx    ON auth_events (ip,    created_at DESC)');
    }

    public function down(): void
    {
        Schema::dropIfExists('auth_events');
    }
};
