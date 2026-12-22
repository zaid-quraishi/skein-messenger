<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

/*
 * Written as SQL because the constraints are the specification, and because `bigint GENERATED
 * ALWAYS AS IDENTITY` has no schema-builder expression.
 *
 * `username IS NULL` is the provisional-account marker.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement(<<<'SQL'
            CREATE TABLE users (
                id            bigint       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                email         varchar(254) NOT NULL,
                username      citext           NULL,
                phone         varchar(20)      NULL,
                display_name  varchar(50)      NULL,
                avatar_url    text             NULL,
                created_at    timestamptz  NOT NULL DEFAULT now(),
                updated_at    timestamptz  NOT NULL DEFAULT now(),

                CONSTRAINT users_profile_complete_together
                    CHECK ((username IS NULL) = (display_name IS NULL)),
                CONSTRAINT users_username_shape
                    CHECK (username IS NULL OR (
                             username ~ '^[A-Za-z][A-Za-z0-9_]{1,28}[A-Za-z0-9]$'
                         AND username !~ '__'))
            )
        SQL);

        DB::statement('CREATE UNIQUE INDEX users_email_unique    ON users (email)');
        DB::statement('CREATE UNIQUE INDEX users_username_unique ON users (username) WHERE username IS NOT NULL');
        DB::statement('CREATE UNIQUE INDEX users_phone_unique    ON users (phone)    WHERE phone    IS NOT NULL');

        // Drives the 30-day provisional purge. Partial, so it holds only the handful of
        // provisional rows rather than every user.
        DB::statement('CREATE INDEX users_provisional_idx ON users (created_at) WHERE username IS NULL');
    }

    public function down(): void
    {
        Schema::dropIfExists('users');
    }
};
