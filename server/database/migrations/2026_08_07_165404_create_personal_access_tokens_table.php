<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema;

/*
 * Sanctum's published migration, EDITED in place rather than followed by a second ALTER
 * migration -- there is no live data to preserve and one file is one truth.
 *
 * The device link lives on the token, not on devices.token_id. Sanctum already hydrates the
 * token model on every authenticated request, so
 * `$request->user()->currentAccessToken()->device_id` costs zero extra queries
 *
 * arrangement would cost a lookup per request on the hottest path in the system.
 */
return new class extends Migration
{
    public function up(): void
    {
        Schema::create('personal_access_tokens', function (Blueprint $table) {
            $table->id();
            $table->morphs('tokenable');
            $table->text('name');
            $table->string('token', 64)->unique();
            $table->text('abilities')->nullable();
            $table->foreignId('device_id')->nullable()
                ->constrained('devices')->cascadeOnDelete();
            $table->timestamp('last_used_at')->nullable();
            $table->timestamp('expires_at')->nullable()->index();
            $table->timestamps();

            $table->index('device_id', 'personal_access_tokens_device_idx');
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('personal_access_tokens');
    }
};
