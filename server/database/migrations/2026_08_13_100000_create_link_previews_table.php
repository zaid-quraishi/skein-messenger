<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

/*
 * A link preview is a DECORATION on a message: fetched after the acknowledgement by
 * `UnfurlLink`, converged by the `rev` bump that job takes, and rendered as a card beneath the
 * bubble.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement(<<<'SQL'
            CREATE TABLE link_previews (
                message_id  bigint         PRIMARY KEY REFERENCES messages(id) ON DELETE CASCADE,
                url         text           NOT NULL,
                title       text               NULL,
                description text               NULL,
                image_key   varchar(80)        NULL,
                created_at  timestamptz(3) NOT NULL DEFAULT now()
            )
        SQL);
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        Schema::dropIfExists('link_previews');
    }
};
