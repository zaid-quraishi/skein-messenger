<?php

declare(strict_types=1);

namespace App\Jobs;

use DateTimeInterface;
use Illuminate\Contracts\Queue\ShouldQueue;
use Illuminate\Foundation\Queue\Queueable;
use Illuminate\Queue\Attributes\DebounceFor;
use Illuminate\Support\Carbon;
use Kreait\Firebase\Contract\Messaging;

/**
 * The read wake, `{"t":"r","read_cid":…}`, and its rate bound: at most one per device per chat
 * per burst of reads.
 *
 * The browser posts `/read` for every message it renders while focused, so an active web chat
 * produces a read every few seconds.
 */
#[DebounceFor(20, maxWait: 60)]
class SendReadWake implements ShouldQueue
{
    use Queueable;

    /** Unbounded attempts; retryUntil() is the only bound, as for the message wake. */
    public int $tries = 0;

    public function __construct(
        public readonly int $deviceId,
        public readonly int $conversationId,
    ) {
        $this->onQueue('push');
    }

    public function debounceId(): string
    {
        return "push:{$this->deviceId}:{$this->conversationId}:r";
    }

    public function retryUntil(): DateTimeInterface
    {
        return Carbon::now()->addSeconds((int) config('skein.push.retry_window'));
    }

    public function handle(Messaging $messaging): void
    {
        $send = new SendPushNotification(
            $this->deviceId,
            $this->conversationId,
            null,
            SendPushNotification::TYPE_READ,
        );

        if ($this->job !== null) {
            $send->setJob($this->job);
        }

        $send->handle($messaging);
    }
}
