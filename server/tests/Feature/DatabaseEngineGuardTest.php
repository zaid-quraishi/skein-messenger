<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;

/*
 * Engine guard
 *
 * The single loudest test in the suite.
 */

it('runs against postgres and refuses to run against anything else', function () {
    $driver = config('database.default');

    expect($driver)->toBe(
        'pgsql',
        "The test suite must run against Postgres. DB_CONNECTION is '{$driver}'.\n".
        "Start it with:  docker compose up -d\n".
        'Create it with: docker exec skein-test-postgres createdb -U skein_app skein_test'
    );

    expect(DB::connection()->getDriverName())->toBe('pgsql');
});

it('is connected to a database whose name says it is a test database', function () {
    // Guards the other direction: a misconfigured DB_DATABASE pointing the suite at the
    // development database would let RefreshDatabase drop it.
    expect(DB::connection()->getDatabaseName())->toContain('test');
});

it('has the postgres features the schema is built on', function () {
    expect(DB::selectOne("select extname from pg_extension where extname = 'citext'"))
        ->not->toBeNull('The citext extension is missing -- migration 2.1 did not run.');

    // The inference target that makes find-or-create race-free, and the partial unique index
    // the duplicate-race recovery keys on. Both are partial indexes; if the engine ever
    // silently created them non-partial, dedupe would break for system messages (client_id IS
    // NULL) instead of ignoring them.
    $partials = DB::select(
        "select indexname from pg_indexes
          where indexname in ('conversations_dm_pair_unique', 'messages_sender_client_unique')
            and indexdef like '%WHERE%'"
    );

    expect($partials)->toHaveCount(2);
});
