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
            CREATE TABLE message_locations (
                message_id bigint        PRIMARY KEY REFERENCES messages(id) ON DELETE RESTRICT,
                lat        numeric(9,6)  NOT NULL,
                lng        numeric(9,6)  NOT NULL,
                label      text              NULL,

                CONSTRAINT message_locations_lat_bounded CHECK (lat BETWEEN -90 AND 90),
                CONSTRAINT message_locations_lng_bounded CHECK (lng BETWEEN -180 AND 180)
            )
        SQL);
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        Schema::dropIfExists('message_locations');
    }
};
