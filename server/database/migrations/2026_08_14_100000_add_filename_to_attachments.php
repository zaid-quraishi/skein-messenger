<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

/*
 * The filename an attachment was sent under is recorded so a saved document keeps its name
 * instead of becoming an attachment id. It is a LABEL and never an instruction: it does not
 * decide the sniffed media type (that is still `finfo`, and still the trust boundary), the
 * kind, the storage key, the cap applied, or the `Content-Type` the bytes are served with. This
 * migration adds the field; the rule that it influences nothing is `CreateAttachment`'s and is
 * asserted there.
 */
return new class extends Migration
{
    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE attachments ADD COLUMN filename varchar(255) NULL');
    }

    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE attachments DROP COLUMN IF EXISTS filename');
    }
};
