<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\QueryException;
use Illuminate\Support\Facades\DB;

/*
 * Operational backstops set on the roles rather than issued per connection, so they cost no
 * round trip and cannot be forgotten by a code path that opens its own connection.
 *
 * lock_timeout 3s a send waiting on the conversation row lock gives up rather than queueing
 * behind a stuck writer statement_timeout 10s bounds any single web query
 * idle_in_transaction_session_timeout 15s kills a transaction abandoned mid-flight, which would
 * otherwise hold the conversation lock and block autovacuum indefinitely
 */
return new class extends Migration
{
    public $withinTransaction = false;

    /** @var array<string, array<string, string>> */
    private const SETTINGS = [
        'skein_app' => [
            'lock_timeout' => '3s',
            'statement_timeout' => '10s',
            'idle_in_transaction_session_timeout' => '15s',
        ],
        'skein_worker' => [
            'statement_timeout' => '60s',
        ],
    ];

    public function up(): void
    {
        foreach (self::SETTINGS as $role => $settings) {
            foreach ($settings as $setting => $value) {
                $this->alterRole($role, "SET {$setting} = '{$value}'");
            }
        }
    }

    public function down(): void
    {
        foreach (self::SETTINGS as $role => $settings) {
            foreach (array_keys($settings) as $setting) {
                $this->alterRole($role, "RESET {$setting}");
            }
        }
    }

    /**
     * Guarded on the role existing so a deployment that has not provisioned skein_worker yet
     * still migrates. A permission failure is NOT swallowed -- a backstop that silently did not
     * apply is worse than a failed migration.
     */
    private const CONCURRENT_TUPLE_RETRIES = 8;

    private function alterRole(string $role, string $action): void
    {
        if (! DB::selectOne('SELECT 1 FROM pg_roles WHERE rolname = ?', [$role])) {
            return;
        }

        for ($attempt = 1; ; $attempt++) {
            try {
                DB::statement("ALTER ROLE \"{$role}\" {$action}");

                return;
            } catch (QueryException $e) {
                // Two faces of one conflict: updating the role's row of settings, and being
                // second to insert it when the role has none yet.
                $transient = str_contains($e->getMessage(), 'tuple concurrently updated')
                    || str_contains($e->getMessage(), 'pg_db_role_setting_databaseid_rol_index');

                if (! $transient || $attempt >= self::CONCURRENT_TUPLE_RETRIES) {
                    throw $e;
                }

                usleep(random_int(20_000, 120_000) * $attempt);
            }
        }
    }
};
