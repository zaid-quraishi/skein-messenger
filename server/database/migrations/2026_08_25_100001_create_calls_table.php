<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

/*
 * One row per 1:1 voice call. The row is the referee: every transition is an UPDATE guarded by
 * the state it expects to leave, so a race loses with zero rows and answers 409 with what the
 * row now says.
 *
 * `state` is the machine (`ringing → active → ended`); `reason` names the terminal edge and is
 * non-null exactly when ended — the paired CHECKs make a "silently over" call unrepresentable.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement(<<<'SQL'
            CREATE TABLE calls (
                id               bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                conversation_id  bigint      NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
                caller_user_id   bigint      NOT NULL REFERENCES users(id)   ON DELETE CASCADE,
                caller_device_id bigint          NULL REFERENCES devices(id) ON DELETE SET NULL,
                callee_user_id   bigint      NOT NULL REFERENCES users(id)   ON DELETE CASCADE,
                state            varchar(8)  NOT NULL DEFAULT 'ringing'
                                             CHECK (state IN ('ringing','active','ended')),
                reason           varchar(10)     NULL
                                             CHECK (reason IN ('completed','declined','cancelled',
                                                               'missed','busy','failed')),
                created_at       timestamptz NOT NULL DEFAULT now(),
                answered_at      timestamptz     NULL,
                ended_at         timestamptz     NULL,

                CONSTRAINT calls_not_self CHECK (caller_user_id <> callee_user_id),
                CONSTRAINT calls_ended_has_reason
                    CHECK (state <> 'ended' OR reason IS NOT NULL),
                CONSTRAINT calls_live_has_no_reason
                    CHECK (state = 'ended' OR reason IS NULL)
            )
        SQL);

        DB::statement(<<<'SQL'
            CREATE UNIQUE INDEX calls_one_live_as_caller
                ON calls (caller_user_id) WHERE state IN ('ringing','active')
        SQL);
        DB::statement(<<<'SQL'
            CREATE UNIQUE INDEX calls_one_live_as_callee
                ON calls (callee_user_id) WHERE state IN ('ringing','active')
        SQL);
    }

    public function down(): void
    {
        DB::statement('DROP TABLE IF EXISTS calls');
    }
};
