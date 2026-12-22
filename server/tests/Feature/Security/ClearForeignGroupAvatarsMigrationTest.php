<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;

it('clears foreign group avatars, touches the row, and keeps minted ones', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');

    $foreign = (int) createGroup($ravi, [], 'Foreign')->assertStatus(201)->json('conversation.id');
    $minted = (int) createGroup($ravi, [], 'Minted', null, mintedAvatarUrl('m'))->assertStatus(201)->json('conversation.id');

    $old = now()->subDay();
    DB::table('conversations')->where('id', $foreign)
        ->update(['avatar_url' => 'https://attacker.example/a.png', 'updated_at' => $old]);
    DB::table('conversations')->where('id', $minted)->update(['updated_at' => $old]);

    $migration = require database_path('migrations/2026_12_19_100000_clear_foreign_group_avatars.php');
    $migration->up();

    $f = DB::table('conversations')->where('id', $foreign)->first();
    $m = DB::table('conversations')->where('id', $minted)->first();

    expect($f->avatar_url)->toBeNull()
        ->and(strtotime((string) $f->updated_at))->toBeGreaterThan($old->getTimestamp() + 3600)
        ->and($m->avatar_url)->toBe(mintedAvatarUrl('m'))
        ->and(strtotime((string) $m->updated_at))->toBe($old->getTimestamp());
});
