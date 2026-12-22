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
            CREATE TABLE stories (
                id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                user_id     bigint       NOT NULL REFERENCES users(id) ON DELETE RESTRICT,
                kind        varchar(8)   NOT NULL,
                storage_key text             NULL,
                mime        varchar(255)     NULL,
                width       integer          NULL,
                height      integer          NULL,
                body        text             NULL,
                palette     integer          NULL,
                created_at  timestamptz(3) NOT NULL DEFAULT now(),
                expires_at  timestamptz(3) NOT NULL,

                CONSTRAINT stories_kind_check CHECK (kind IN ('image', 'text')),
                CONSTRAINT stories_image_has_file CHECK (kind <> 'image' OR storage_key IS NOT NULL),
                CONSTRAINT stories_text_has_body CHECK (kind <> 'text' OR body IS NOT NULL)
            )
        SQL);

        DB::statement('CREATE INDEX stories_user_idx ON stories (user_id, created_at)');
        DB::statement('CREATE INDEX stories_due_idx ON stories (expires_at)');

        DB::statement(<<<'SQL'
            CREATE TABLE story_views (
                story_id  bigint      NOT NULL REFERENCES stories(id) ON DELETE CASCADE,
                viewer_id bigint      NOT NULL REFERENCES users(id) ON DELETE RESTRICT,
                viewed_at timestamptz(3) NOT NULL DEFAULT now(),

                PRIMARY KEY (story_id, viewer_id)
            )
        SQL);
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        Schema::dropIfExists('story_views');
        Schema::dropIfExists('stories');
    }
};
