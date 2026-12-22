<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

/*
 * A block is one user's decision about one other user. It is DIRECTED -- the blocker and the
 * blocked -- rather than mutual, because "A blocked B" and "B blocked A" are different facts
 * that a user may reverse independently, and a mutual state would let one of them clear the
 * other's decision.
 *
 * The primary key is the idempotency, the same device `reactions` and `message_stars` use:
 * blocking twice is one row, unblocking an unblocked user is a zero-row `DELETE`, and neither
 * IS an ERROR. Set and clear, expressed through the same idempotent verb rather than through a
 * toggle -- the house style `/pinned` and `/muted` established.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement(<<<'SQL'
            CREATE TABLE blocks (
                blocker_id bigint         NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                blocked_id bigint         NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                created_at timestamptz(3) NOT NULL DEFAULT now(),

                PRIMARY KEY (blocker_id, blocked_id),

                CONSTRAINT blocks_not_self CHECK (blocker_id <> blocked_id)
            )
        SQL);

        DB::statement('CREATE INDEX blocks_blocked_idx ON blocks (blocked_id, blocker_id)');
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        Schema::dropIfExists('blocks');
    }
};
