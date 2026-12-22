<?php

declare(strict_types=1);

namespace App\Jobs;

use App\Actions\Calls\TransitionCall;
use Illuminate\Contracts\Queue\ShouldQueue;
use Illuminate\Foundation\Queue\Queueable;

/**
 * The server-side ring referee: 45 seconds after a call is placed, a still-`ringing` call
 * becomes `ended(missed)` and both sides hear about it. Client ring timers are cosmetics; this
 * job is the mechanism.
 *
 * The guarded UPDATE makes the job idempotent and race-safe for free: if the call was
 * answered, declined or cancelled in the meantime, the guard misses, nothing is written and
 * nothing is fanned.
 */
class TimeoutCall implements ShouldQueue
{
    use Queueable;

    public const RING_SECONDS = 45;

    public function __construct(public readonly int $callId) {}

    public function handle(TransitionCall $transition): void
    {
        $row = $transition->to($this->callId, ['ringing'], 'ended', 'missed');
        if ($row !== null) {
            $transition->fan('call.end', $row, ['reason' => 'missed']);
        }
    }
}
