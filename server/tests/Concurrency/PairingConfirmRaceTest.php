<?php

declare(strict_types=1);

use App\Actions\Pairing\OpenPairingSession;
use App\Models\User;
use Illuminate\Foundation\Testing\DatabaseTruncation;
use Illuminate\Support\Facades\DB;
use Tests\TestCase;

uses(TestCase::class, DatabaseTruncation::class);

/**
 * How many codes the two processes fight over. Each one is an independent race, so the count
 * is how many chances the run gets: one code would pass by luck roughly half the time even
 * with a read-then-write implementation.
 */
define('PAIRING_CONTESTED', (int) (getenv('SKEIN_PAIRING_RACE_CODES') ?: 30));

/**
 * One user with NO devices, and PAIRING_CONTESTED live pairing sessions -- all committed
 * before any child starts.
 *
 * The user deliberately holds no push-token device: a confirmation notifies the account's
 * other devices, and with `QUEUE_CONNECTION=sync` in the children a dispatched wake would
 * reach for Firebase, which no test environment has credentials for. Nothing about the race
 * depends on the notification.
 *
 * @return array{user: int, codes: list<string>}
 */
function pairingRaceArena(): array
{
    $user = User::factory()->create();

    $open = app(OpenPairingSession::class);
    $codes = [];

    for ($i = 1; $i <= PAIRING_CONTESTED; $i++) {
        $codes[] = $open->handle("Contested {$i}")['code'];
    }

    return ['user' => (int) $user->id, 'codes' => $codes];
}

/**
 * Two argv arrays walking the SAME codes in the SAME order as the SAME user -- which is also
 * the realistic shape of the bug, since the two requests a racing client sends both carry that
 * user's own credential.
 *
 * @param  list<string>  $codes
 * @return list<array<int, string>>
 */
function pairingRaceCommands(int $userId, array $codes): array
{
    $argv = [
        PHP_BINARY,
        'artisan',
        'skein:burst-confirm-pairing',
        '--user='.$userId,
        '--codes='.implode(',', $codes),
    ];

    return [$argv, $argv];
}

/** Lines of one child's stdout beginning with `$prefix`. */
function pairingRaceLines(string $output, string $prefix): array
{
    return array_values(array_filter(
        preg_split('/\R/', trim($output)) ?: [],
        static fn (string $line) => str_starts_with($line, $prefix."\t"),
    ));
}

beforeEach(function () {
    // A cached config file makes every child ignore the environment handed to it and connect
    // to whatever was baked in -- most likely the development database. Fail here rather than
    // truncating the wrong database.
    expect(file_exists(base_path('bootstrap/cache/config.php')))
        ->toBeFalse('Run `php artisan config:clear` first: a cached config would send the child processes at the wrong database.');
});

it('creates exactly one device per code under concurrent confirmation', function () {
    ['user' => $userId, 'codes' => $codes] = pairingRaceArena();

    ['results' => $results] = runConcurrently(pairingRaceCommands($userId, $codes));

    $confirmed = [];
    $refused = 0;

    foreach ($results as $result) {
        expect($result->successful())->toBeTrue($result->errorOutput());

        foreach (pairingRaceLines($result->output(), 'OK') as $line) {
            [, $code, $deviceId] = explode("\t", $line);
            $confirmed[$code][] = (int) $deviceId;
        }

        $refused += count(pairingRaceLines($result->output(), 'ERR'));
    }

    // Every code confirmed EXACTLY ONCE across both backends, and every other attempt refused
    // -- never a second device, never a second success.
    expect($confirmed)->toHaveCount(PAIRING_CONTESTED)
        ->and($refused)->toBe(PAIRING_CONTESTED);

    foreach ($confirmed as $code => $deviceIds) {
        expect($deviceIds)->toHaveCount(1, "code {$code} was confirmed more than once");
    }

    // The database agrees with what the processes reported, which is the assertion that would
    // still fail if a losing transaction had left its device behind.
    $devices = DB::table('devices')->where('user_id', $userId)->where('platform', 'web')->get();

    expect($devices)->toHaveCount(PAIRING_CONTESTED)
        ->and($devices->pluck('id')->map(fn ($id) => (int) $id)->sort()->values()->all())
        ->toBe(collect($confirmed)->flatten()->sort()->values()->all());

    // Every session is confirmed, points at a real device, and holds no credential -- the mint
    // is at collection and no collection has happened.
    $rows = DB::table('pairing_codes')->get();

    expect($rows)->toHaveCount(PAIRING_CONTESTED)
        ->and($rows->whereNull('confirmed_at')->count())->toBe(0)
        ->and($rows->whereNull('device_id')->count())->toBe(0)
        ->and($rows->whereNotNull('consumed_at')->count())->toBe(0)
        ->and(DB::table('personal_access_tokens')->count())->toBe(0);

    // The losing attempt was charged to the session it named, exactly once.
    expect($rows->pluck('attempts_left')->map(fn ($n) => (int) $n)->unique()->all())
        ->toBe([(int) config('skein.pairing.max_attempts') - 1]);
});
