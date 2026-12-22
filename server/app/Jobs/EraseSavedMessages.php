<?php

declare(strict_types=1);

namespace App\Jobs;

use App\Actions\Users\SweepSavedMessages;
use Illuminate\Contracts\Queue\ShouldQueue;
use Illuminate\Foundation\Queue\Queueable;

class EraseSavedMessages implements ShouldQueue
{
    use Queueable;

    public int $tries = 3;

    public function __construct(private readonly int $userId)
    {
        $this->onQueue('default');
    }

    public function handle(SweepSavedMessages $sweep): void
    {
        $sweep->handle($this->userId);
    }
}
