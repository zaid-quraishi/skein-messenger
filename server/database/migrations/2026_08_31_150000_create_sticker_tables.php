<?php

declare(strict_types=1);

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    private const OLD = "type IN ('text','media','voice','call','system','poll','contact','location')";

    private const NEW = "type IN ('text','media','voice','call','system','poll','contact','location','sticker')";

    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement(<<<'SQL'
            CREATE TABLE sticker_packs (
                id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                key        varchar(64)  NOT NULL UNIQUE,
                title      varchar(120) NOT NULL,
                position   integer      NOT NULL DEFAULT 0,
                created_at timestamptz  NOT NULL DEFAULT now()
            )
        SQL);

        DB::statement(<<<'SQL'
            CREATE TABLE stickers (
                id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                pack_id     bigint       NOT NULL REFERENCES sticker_packs(id) ON DELETE RESTRICT,
                position    integer      NOT NULL DEFAULT 0,
                storage_key text         NOT NULL,
                width       integer      NOT NULL,
                height      integer      NOT NULL,
                created_at  timestamptz  NOT NULL DEFAULT now()
            )
        SQL);

        DB::statement('CREATE INDEX stickers_pack_idx ON stickers (pack_id, position)');

        DB::statement(<<<'SQL'
            CREATE TABLE message_stickers (
                message_id bigint PRIMARY KEY REFERENCES messages(id) ON DELETE RESTRICT,
                sticker_id bigint NOT NULL REFERENCES stickers(id) ON DELETE RESTRICT
            )
        SQL);

        DB::statement('ALTER TABLE messages DROP CONSTRAINT messages_type_check');
        DB::statement('ALTER TABLE messages ADD CONSTRAINT messages_type_check CHECK ('.self::NEW.')');
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE messages DROP CONSTRAINT messages_type_check');
        DB::statement('ALTER TABLE messages ADD CONSTRAINT messages_type_check CHECK ('.self::OLD.')');

        Schema::dropIfExists('message_stickers');
        Schema::dropIfExists('stickers');
        Schema::dropIfExists('sticker_packs');
    }
};
