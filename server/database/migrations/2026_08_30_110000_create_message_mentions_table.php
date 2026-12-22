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
            CREATE TABLE message_mentions (
                message_id bigint NOT NULL REFERENCES messages(id) ON DELETE RESTRICT,
                user_id    bigint NOT NULL REFERENCES users(id)    ON DELETE RESTRICT,

                PRIMARY KEY (message_id, user_id)
            )
        SQL);
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        Schema::dropIfExists('message_mentions');
    }
};
