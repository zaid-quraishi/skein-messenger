<?php

declare(strict_types=1);

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

return new class extends Migration
{
    private const OLD = "type IN ('text','media','voice','call','system')";

    private const NEW = "type IN ('text','media','voice','call','system','poll','contact','location')";

    public function up(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE messages DROP CONSTRAINT messages_type_check');
        DB::statement('ALTER TABLE messages ADD CONSTRAINT messages_type_check CHECK ('.self::NEW.')');
    }

    /**
     * The down path can only succeed on a database holding none of the three new types —
     * narrowing a CHECK is validated against existing rows, so a rollback after a single poll
     * has been sent will fail loudly rather than silently discard it. That is the correct
     * behaviour and not a defect: the rows are the data, and a migration is not entitled to
     * delete them to make itself reversible.
     */
    public function down(): void
    {
        DB::statement("SET lock_timeout = '3s'");

        DB::statement('ALTER TABLE messages DROP CONSTRAINT messages_type_check');
        DB::statement('ALTER TABLE messages ADD CONSTRAINT messages_type_check CHECK ('.self::OLD.')');
    }
};
