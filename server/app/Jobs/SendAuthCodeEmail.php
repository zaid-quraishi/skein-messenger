<?php

declare(strict_types=1);

namespace App\Jobs;

use App\Support\EventLog;
use Carbon\CarbonImmutable;
use DateTimeInterface;
use Illuminate\Contracts\Queue\ShouldQueue;
use Illuminate\Foundation\Queue\Queueable;
use Illuminate\Support\Facades\Mail;
use Throwable;

/**
 * Delivers one verification code, asynchronously, so the 202 is never contingent on the mail
 * provider -- a provider outage must be indistinguishable from a healthy provider at the API
 * boundary.
 *
 * `retryUntil()` returns the code's own `expires_at` rather than a number someone has to keep
 * in step with the ten-minute TTL.
 */
class SendAuthCodeEmail implements ShouldQueue
{
    use Queueable;

    /** Unbounded attempts; retryUntil() is the only bound. */
    public int $tries = 0;

    public function __construct(
        public readonly string $email,
        public readonly string $code,
        public readonly CarbonImmutable $expiresAt,
    ) {
        $this->onQueue('mail');
    }

    public function retryUntil(): DateTimeInterface
    {
        return $this->expiresAt;
    }

    /**
     * Exponential backoff inside the code's lifetime.
     *
     * @return list<int>
     */
    public function backoff(): array
    {
        return [5, 15, 60, 120];
    }

    public function handle(): void
    {
        $minutes = (int) round(((int) config('skein.auth.code_ttl')) / 60);

        $body = <<<TEXT
            Your Skein verification code is {$this->code}

            It is valid for {$minutes} minutes and can be used once.

            This code was requested from the Skein app. If you did not request
            it, you can ignore this message.
            TEXT;

        Mail::raw($body, function ($message): void {
            $message->to($this->email)->subject('Your Skein verification code');
        });
    }

    /**
     * A hard bounce or a suppressed address is recorded for operational visibility only. It
     * never changes the response the caller already received, and never carries the code.
     */
    public function failed(?Throwable $e): void
    {
        EventLog::warn('auth.mail.failed', [
            'email_hash' => hash('sha256', $this->email),
            'reason' => $e?->getMessage(),
        ]);
    }
}
