<?php

declare(strict_types=1);

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement(<<<'SQL'
            CREATE TABLE polls (
                message_id bigint         PRIMARY KEY REFERENCES messages(id) ON DELETE RESTRICT,
                options    jsonb          NOT NULL,
                multi      boolean        NOT NULL DEFAULT false,
                closed_at  timestamptz(3)     NULL,

                CONSTRAINT polls_options_is_array
                    CHECK (jsonb_typeof(options) = 'array'),

                CONSTRAINT polls_options_bounded
                    CHECK (jsonb_array_length(options) BETWEEN 2 AND 12)
            )
        SQL);

        DB::statement(<<<'SQL'
            CREATE TABLE poll_votes (
                message_id bigint         NOT NULL REFERENCES polls(message_id) ON DELETE RESTRICT,
                user_id    bigint         NOT NULL REFERENCES users(id)         ON DELETE RESTRICT,
                option_idx smallint       NOT NULL,
                created_at timestamptz(3) NOT NULL DEFAULT now(),

                PRIMARY KEY (message_id, user_id, option_idx),

                CONSTRAINT poll_votes_option_idx_non_negative
                    CHECK (option_idx >= 0)
            )
        SQL);

        /*
         * The bound that makes an out-of-range vote impossible at the schema level rather than
         * at the application's discretion.
         *
         * It is a trigger and not a CHECK because a CHECK may not reference another table --
         * the option count lives on `polls`, the index on `poll_votes`.
         */
        /*
         * OR REPLACE, not a bare CREATE: dropping a table does not drop a function, so a
         * `migrate:fresh` against a database this migration has already touched leaves the
         * function behind and a bare CREATE fails with 42723. The test suite rebuilds the
         * schema constantly, so the idempotent form is the only one that survives its own
         * second run.
         */
        DB::statement(<<<'SQL'
            CREATE OR REPLACE FUNCTION poll_votes_option_in_range() RETURNS trigger AS $$
            DECLARE
                option_count integer;
            BEGIN
                SELECT jsonb_array_length(options) INTO option_count
                  FROM polls WHERE message_id = NEW.message_id;

                IF NEW.option_idx >= option_count THEN
                    RAISE EXCEPTION
                        'poll option % out of range for poll % (% options)',
                        NEW.option_idx, NEW.message_id, option_count
                        USING ERRCODE = 'check_violation';
                END IF;

                RETURN NEW;
            END;
            $$ LANGUAGE plpgsql
        SQL);

        DB::statement(<<<'SQL'
            CREATE TRIGGER poll_votes_option_in_range
                BEFORE INSERT ON poll_votes
                FOR EACH ROW EXECUTE FUNCTION poll_votes_option_in_range()
        SQL);
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        Schema::dropIfExists('poll_votes');
        DB::statement('DROP FUNCTION IF EXISTS poll_votes_option_in_range()');
        Schema::dropIfExists('polls');
    }
};
