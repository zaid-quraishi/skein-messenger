<?php

declare(strict_types=1);

use App\Console\Commands\IssueAuthCodeCommand;
use App\Support\Normalise;
use Illuminate\Support\Facades\Artisan;
use Symfony\Component\Console\Application as SymfonyApplication;
use Symfony\Component\Console\Input\ArrayInput;
use Symfony\Component\Console\Output\BufferedOutput;

/* skein:issue-auth-code -- the fixture door onto IssueAuthCode */

it('prints exactly six digits and nothing else, and the code verifies', function () {
    $email = 'door@example.com';

    $exit = Artisan::call('skein:issue-auth-code', ['email' => $email]);
    $printed = Artisan::output();

    expect($exit)->toBe(0);
    // Trimmed then matched whole, so a stray banner, warning or second line fails here rather
    // than in a Node regex three directories away.
    expect(trim($printed))->toMatch('/^\d{6}$/');

    // The claim that matters: it is a code the REAL route accepts. Anything that mints a code
    // the product would refuse is worse than useless -- the fixture would fail with `401
    // invalid_code` at a call site that has nothing wrong with it.
    $this->postJson('/api/v1/auth/verify', [
        'email' => $email,
        'code' => trim($printed),
        'device' => ['name' => 'Door', 'platform' => 'android'],
    ])->assertOk();
});

it('normalises the address exactly as /auth/start does', function () {
    // `auth_codes.email` is the primary key and the normalised form is the stored form, so a
    // command that skipped Normalise would write a row under a key /auth/verify never looks at
    // -- and the code would be refused for a reason no error message mentions.
    $exit = Artisan::call('skein:issue-auth-code', ['email' => '  MiXeD@Example.COM  ']);

    expect($exit)->toBe(0);

    $this->assertDatabaseHas('auth_codes', [
        'email' => Normalise::email('mixed@example.com'),
    ]);
});

it('refuses an empty address rather than issuing against an empty key', function () {
    expect(Artisan::call('skein:issue-auth-code', ['email' => '   ']))->toBe(2);

    expect(DB::table('auth_codes')->where('email', '')->exists())->toBeFalse();
});

it('does not exist outside local and testing', function () {
    // Not "returns an error": Symfony consults isEnabled() before the command is listed or
    // resolved, so in production there is no such command to run.
    $command = app(IssueAuthCodeCommand::class);
    $command->setLaravel($this->app);

    expect($command->isEnabled())->toBeTrue();

    /*
     * `$this->app['env']` directly, and NOT `detectEnvironment(fn () => 'production')`.
     *
     * detectEnvironment hands `$_SERVER['argv']` to EnvironmentDetector, which returns the
     * value of a `--env=` argument without ever calling the closure when one is present
     * (EnvironmentDetector.php:43-52, reached from Application.php:793-799).
     */
    $this->app['env'] = 'production';

    expect($command->isEnabled())->toBeFalse();

    /*
     * And the CONSEQUENCE, not merely the flag -- because "the command does not exist in
     * production" is the security claim, and `isEnabled() === false` is only its premise.
     * Symfony's `addCommand()` detaches a disabled command and returns null
     * (vendor/symfony/console/Application.php:601-605), so `has()`
     *
     * anything runs (Illuminate\Console\Application.php:157-168) -- answers false and there is
     * nothing to resolve. A bare Symfony application rather than this app's own: the booted one
     * already holds the command from when the environment was `testing`, and re-registering it
     * there would be a test that edits the application it is asserting about.
     */
    $console = new SymfonyApplication;

    expect($console->addCommand($command))->toBeNull();
    expect($console->has('skein:issue-auth-code'))->toBeFalse();

    $this->app['env'] = 'testing';
});

it('still refuses in handle() on the one path that never consults isEnabled()', function () {
    $command = app(IssueAuthCodeCommand::class);
    $command->setLaravel($this->app);

    $input = new ArrayInput(['email' => 'seam@example.com']);
    $input->setInteractive(false);
    $output = new BufferedOutput;

    $this->app['env'] = 'production';

    try {
        $exit = $command->run($input, $output);
    } finally {
        // In a `finally` so the assertions below always read the environment the rest of this
        // file assumes, even if run() throws rather than returning. (Pest builds a fresh
        // application per test, so nothing can leak into the next case either way -- this is
        // about the lines under it.)
        $this->app['env'] = 'testing';
    }

    expect($exit)->toBe(1);
    expect($output->fetch())->toContain('refused outside local/testing');

    // The claim that actually matters: it refused BEFORE minting anything.
    expect(DB::table('auth_codes')->where('email', 'seam@example.com')->exists())->toBeFalse();
});
