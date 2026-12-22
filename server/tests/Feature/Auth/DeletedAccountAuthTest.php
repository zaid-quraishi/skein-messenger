<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;

it('refuses every request from a deleted account, even one whose device was never explicitly revoked', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn('ravi@example.com', 'ravi_k');

    // Confirms the token authenticates BEFORE the tombstone lands, so the 401 below is
    // provably caused by `deleted_at` and nothing else.
    test()->withToken($ravi)->getJson('/api/v1/conversations')->assertOk();

    DB::update('UPDATE users SET deleted_at = now() WHERE id = :id', ['id' => $raviUser->id]);

    test()->withToken($ravi)->getJson('/api/v1/conversations')->assertStatus(401);
});
