<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Actions\Auth\IssueAuthCode;
use App\Support\Normalise;
use Illuminate\Console\Command;

/**
 * A TEST SEAM, not a product route: mint one sign-in code for one address and print it.
 *
 * The six-digit code exists in plaintext in exactly one place outside the request that minted
 * it -- the queued `SendAuthCodeEmail` job, whose mail a dev environment writes to
 * `storage/logs/laravel.log` (`MAIL_MAILER=log`). There is no endpoint, table or column that
 * hands it back, and that is deliberate.
 */
class IssueAuthCodeCommand extends Command
{
    protected $signature = 'skein:issue-auth-code
        {email : The address to mint a code for; normalised exactly as /auth/start normalises it}';

    protected $description = '[dev/test only] Mint a sign-in code for an address and print it';

    /**
     * The environments in which this seam is permitted to exist. `testing` is included because
     * `php artisan test` boots the console kernel and a command that is absent there cannot be
     * asserted about.
     */
    private const ALLOWED = ['local', 'testing'];

    /**
     * Symfony consults this before the command is listed OR run, so outside local/testing
     * there is no such command rather than a command that refuses. That difference is the
     * point: nothing to discover, nothing to misconfigure back on.
     */
    public function isEnabled(): bool
    {
        return $this->getLaravel()->environment(self::ALLOWED);
    }

    /**
     * A refusal, on STDERR, carrying the exit code that goes with it.
     *
     * `$this->error()` does not write to stderr, which is the one thing this command needed of
     * it. `InteractsWithIO::error()` is `line($string, 'error')`
     * (`vendor/laravel/framework/src/Illuminate/Console/Concerns/InteractsWithIO.php:357-360`)
     * and `line()` writes `$this->output->writeln()` (same file, 319-324) -- the `OutputStyle`
     * wrapping STDOUT.
     */
    private function refuse(string $message, int $exit): int
    {
        $this->output->getErrorStyle()->writeln("<error>{$message}</error>");

        return $exit;
    }

    public function handle(IssueAuthCode $issue): int
    {
        if (! app()->environment(self::ALLOWED)) {
            return $this->refuse(
                'skein:issue-auth-code is a test seam and is refused outside '.implode('/', self::ALLOWED).'.',
                self::FAILURE
            );
        }

        $email = Normalise::email($this->argument('email'));

        if ($email === '') {
            return $this->refuse('An email address is required.', self::INVALID);
        }

        $issued = $issue->handle($email);

        /*
         * `null` means the address is locked out -- five wrong codes inside the window -- and
         * the action returns it rather than throwing because /auth/start must answer
         * identically either way. A fixture is not an enumeration oracle, so here it is simply
         * the failure it is, named.
         */
        if ($issued === null) {
            return $this->refuse(
                "No code issued for {$email}: the address is locked out until the lockout expires.",
                self::FAILURE
            );
        }

        // The code, alone, on stdout, with nothing around it -- callers do `.trim()` and
        // nothing more. Everything else this command has to say goes to stderr, through {@see
        // refuse}, so that stdout carrying anything but six digits means something ELSE in
        // this checkout wrote to it (a deprecation notice, a discovery line) and not that the
        // command refused. Both callers' "not six digits" messages say so.
        $this->line($issued['code']);

        return self::SUCCESS;
    }
}
