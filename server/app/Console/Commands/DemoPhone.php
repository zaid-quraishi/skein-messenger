<?php

declare(strict_types=1);

namespace App\Console\Commands;

use Illuminate\Console\Command;
use Illuminate\Http\Client\PendingRequest;
use Illuminate\Http\Client\RequestException;
use Illuminate\Support\Facades\Http;
use Illuminate\Support\Str;

/**
 * Stands in for the phone, so the web client can be tried without building the Android app.
 *
 * A browser never signs in by itself: it shows a code, and a phone that is already signed in
 * confirms it. This does the phone's half over the public API and nothing else -- it asks for a
 * sign-in code by email, trades that code for a device credential, and confirms the browser
 * with it. No route, limiter or check is bypassed.
 */
class DemoPhone extends Command
{
    protected $signature = 'demo:phone
        {email : asha@example.com, ravi@example.com, or any new address}
        {--code= : The six-digit code from the email; asked for when absent}
        {--pair= : The code the browser shows; asked for when absent}';

    protected $description = '[local only] Sign in as a phone and link the browser to it';

    public function isEnabled(): bool
    {
        return $this->getLaravel()->environment(['local', 'testing']);
    }

    public function handle(): int
    {
        $email = (string) $this->argument('email');

        try {
            $code = (string) $this->option('code');
            if ($code === '') {
                $this->api()->post('/auth/start', ['email' => $email])->throw();
                $code = (string) $this->ask("A sign-in code was emailed to {$email}. Open the mail catcher and enter it");
            }

            $session = $this->api()->post('/auth/verify', [
                'email' => $email,
                'code' => trim($code),
                'policy_accepted' => true,
                'device' => ['name' => 'Demo phone', 'platform' => 'android'],
            ])->throw();

            $phone = $this->api()->withToken((string) $session->json('token'));

            if ($session->json('needs_profile') === true) {
                $name = Str::before($email, '@');
                $phone->post('/auth/profile', [
                    'username' => Str::slug($name, '_'),
                    'display_name' => Str::headline($name),
                ])->throw();
            }

            $pair = (string) ($this->option('pair') ?? $this->ask('Enter the code the browser shows'));
            $phone->post('/devices/link', ['code' => trim($pair)])->throw();
        } catch (RequestException $refused) {
            if ($refused->response->status() === 429) {
                $this->error('One sign-in code a minute is sent to an address. Wait a minute and run this again.');

                return self::FAILURE;
            }

            $this->error('Refused: '.$refused->response->status().' '.$refused->response->body());

            return self::FAILURE;
        }

        $this->info("The browser is signed in as {$email}.");

        return self::SUCCESS;
    }

    private function api(): PendingRequest
    {
        return Http::baseUrl('http://127.0.0.1:8080/api/v1')->acceptJson()->asJson()->timeout(10);
    }
}
