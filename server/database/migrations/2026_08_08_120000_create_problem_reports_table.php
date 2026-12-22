<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::create('problem_reports', function (Blueprint $table) {
            $table->bigIncrements('id');

            // Nullable and ON DELETE SET NULL rather than cascade: a report from a user who
            // has since been deleted is still the only evidence of whatever they were
            // reporting.
            $table->foreignId('user_id')->nullable()->constrained()->nullOnDelete();
            $table->foreignId('device_id')->nullable()->constrained()->nullOnDelete();

            $table->string('app_version', 32)->nullable();
            $table->string('platform', 16)->nullable();
            $table->string('os_version', 32)->nullable();
            $table->string('note', 500)->nullable();

            // The ring buffer, as JSON. jsonb rather than json so a triage query can index
            // into it without reparsing every row.
            $table->jsonb('entries');
            $table->unsignedSmallInteger('entry_count');

            $table->timestampTz('created_at');
        });

        // Triage reads this newest-first, and the retention sweep reads it oldest-first; one
        // index serves both.
        DB::statement('CREATE INDEX problem_reports_recent_idx ON problem_reports (created_at DESC)');

        // "Show me every report mentioning this client_id" is the query that makes an
        // unanswerable report answerable, and without this index it is a sequential scan over
        // every report ever filed.
        DB::statement('CREATE INDEX problem_reports_entries_idx ON problem_reports USING gin (entries jsonb_path_ops)');
    }

    public function down(): void
    {
        Schema::dropIfExists('problem_reports');
    }
};
