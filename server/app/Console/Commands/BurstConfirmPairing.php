<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Actions\Pairing\ConfirmPairing;
use App\Exceptions\ApiException;
use App\Models\User;
use Illuminate\Console\Command;
use Throwable;

/**
 * `skein:burst-send`'s and `skein:burst-react`'s counterpart for pairing confirmations, and it
 * exists for exactly their reason: the concurrency suite needs N separate OS processes, each
 * holding its own Postgres connection. Threads cannot produce a real interleaving of two
 * Postgres backends at READ COMMITTED, and mocking `DB::transaction` contention only proves the
 * mock works.
 *
 * It calls the action -- the same code path `POST /devices/link` calls, with the same guarded
 * `UPDATE`, the same device creation inside the same transaction and the same refusal. A
 * command that reimplemented the claim would prove the command correct and the product nothing.
 */
class BurstConfirmPairing extends Command
{
    protected $signature = 'skein:burst-confirm-pairing
        {--codes= : Comma-separated pairing codes, one confirmation per code, in order}
        {--user= : User id to confirm as}';

    protected $description = 'Confirm pairing codes through the ConfirmPairing action (concurrency suite)';

    public function handle(): int
    {
        $userId = (int) $this->option('user');

        $codes = array_values(array_filter(
            explode(',', (string) $this->option('codes')),
            static fn (string $code) => $code !== '',
        ));

        if ($userId <= 0 || $codes === []) {
            $this->error('--user and --codes are required.');

            return self::INVALID;
        }

        $user = User::query()->findOrFail($userId);
        $confirm = app(ConfirmPairing::class);
        $failures = 0;

        foreach ($codes as $code) {
            try {
                $device = $confirm->handle($user, $code);

                $this->line(implode("\t", ['OK', $code, (string) $device->id]));
            } catch (ApiException $e) {
                $this->line(implode("\t", ['ERR', $code, $e->errorCode->value]));
            } catch (Throwable $e) {
                // Never swallowed and never retried.
                $failures++;
                $this->line("ERR\t{$code}\tserver_error\t".str_replace(["\n", "\t"], ' ', $e->getMessage()));
            }
        }

        if ($failures > 0) {
            $this->error("{$failures} confirmation(s) failed for reasons other than an API refusal.");

            return self::FAILURE;
        }

        return self::SUCCESS;
    }
}
