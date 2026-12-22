<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

/*
 * Albums were grouped by `created_at` proximity. The server stamps `created_at` at insert and
 * media sends go one at a time, so a slow upload split a multi-photo send after the ack, for
 * the sender and for every recipient. `album_id` is the batch identity that survives the ack: a
 * UUID the sending device mints for one send of two or more visual items, or null.
 *
 * `uuid NULL` with no default: Postgres adds a nullable column with no default as catalogue
 * metadata and rewrites nothing.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE messages ADD COLUMN album_id uuid NULL');
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE messages DROP COLUMN IF EXISTS album_id');
    }
};
