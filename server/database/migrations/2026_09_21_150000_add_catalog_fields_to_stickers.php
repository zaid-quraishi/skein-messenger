<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE sticker_packs ADD COLUMN listed boolean NOT NULL DEFAULT true');
        DB::statement('ALTER TABLE sticker_packs ADD COLUMN attribution text NULL');
        DB::statement('ALTER TABLE sticker_packs ADD COLUMN license_url text NULL');
        DB::statement('ALTER TABLE sticker_packs ADD COLUMN license_text text NULL');

        DB::statement("ALTER TABLE stickers ADD COLUMN mime varchar(32) NOT NULL DEFAULT 'image/png'");
        DB::statement('ALTER TABLE stickers ADD COLUMN thumb_key text NULL');
        DB::statement('ALTER TABLE stickers ADD COLUMN emoji varchar(32) NULL');
        DB::statement('ALTER TABLE stickers ADD COLUMN animated boolean NOT NULL DEFAULT false');
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE stickers DROP COLUMN IF EXISTS animated');
        DB::statement('ALTER TABLE stickers DROP COLUMN IF EXISTS emoji');
        DB::statement('ALTER TABLE stickers DROP COLUMN IF EXISTS thumb_key');
        DB::statement('ALTER TABLE stickers DROP COLUMN IF EXISTS mime');

        DB::statement('ALTER TABLE sticker_packs DROP COLUMN IF EXISTS license_text');
        DB::statement('ALTER TABLE sticker_packs DROP COLUMN IF EXISTS license_url');
        DB::statement('ALTER TABLE sticker_packs DROP COLUMN IF EXISTS attribution');
        DB::statement('ALTER TABLE sticker_packs DROP COLUMN IF EXISTS listed');
    }
};
