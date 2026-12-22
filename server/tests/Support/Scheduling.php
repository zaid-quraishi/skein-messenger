<?php

declare(strict_types=1);

namespace Tests\Support;

use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;

/** The things every scheduling test needs, in one autoloaded place. */
final class Scheduling
{
    /**
     * A park: `POST /conversations/{id}/messages` carrying `scheduled_at`.
     *
     * The same route and the same envelope an ordinary send takes, because a park IS a send
     * request by route and by cost -- the parameter is guarded, not woven in.
     *
     * @param  array<string, mixed>  $d  merged over `d`, so a test can override
     *                                   `type`, or add a `parent_message_id`
     */
    public static function park(
        string $token,
        int $conversationId,
        string $body,
        string $scheduledAt,
        ?string $clientId = null,
        array $d = [],
    ): TestResponse {
        return test()->withToken($token)->postJson("/api/v1/conversations/{$conversationId}/messages", [
            'v' => 1,
            't' => 'msg.send',
            'client_id' => $clientId ?? (string) Str::uuid(),
            'cid' => (string) $conversationId,
            'd' => array_merge(['type' => 'text', 'body' => $body, 'scheduled_at' => $scheduledAt], $d),
        ]);
    }

    /** An instant `$seconds` from now, in the one timestamp shape this wire uses. */
    public static function at(int $seconds): string
    {
        return now()->addSeconds($seconds)->toIso8601ZuluString('millisecond');
    }

    /**
     * Makes every pending row due, and ages the park instant so it is distinguishable from the
     * promotion instant.
     *
     * `RefreshDatabase` wraps a test in one transaction and `now()` is the TRANSACTION
     * timestamp, so a park and its promotion otherwise share one instant.
     */
    public static function makeDue(): void
    {
        DB::update(<<<'SQL'
            UPDATE scheduled_messages
               SET scheduled_at = now() - interval '1 second',
                   created_at   = created_at - interval '1 hour'
             WHERE canceled_at IS NULL AND promoted_at IS NULL
        SQL);
    }

    /** The command the scheduler invokes, run by hand. */
    public static function promote(): void
    {
        test()->artisan('skein:promote-scheduled')->assertSuccessful();
    }
}
