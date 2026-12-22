<?php

declare(strict_types=1);

namespace App\Support;

use Illuminate\Support\Facades\Log;
use Psr\Log\LoggerInterface;

/**
 * The application's own structured event lines -- msg.received, msg.deduped, msg.committed,
 * fanout.socket, fanout.push.* -- go here and nowhere else.
 *
 * Two properties are load-bearing:
 *
 * - every line is one JSON object on one line, so the 2am triage tree is a grep;
 * - every context array is scrubbed, so a body or a preview can never be smuggled into the log
 *   by a caller that passed the wrong array.
 */
final class EventLog
{
    /** @param  array<string, mixed>  $context */
    public static function write(string $event, array $context = []): void
    {
        self::channel()->info($event, Scrub::keys($context));
    }

    /** @param  array<string, mixed>  $context */
    public static function warn(string $event, array $context = []): void
    {
        self::channel()->warning($event, Scrub::keys($context));
    }

    /** @param  array<string, mixed>  $context */
    public static function critical(string $event, array $context = []): void
    {
        self::channel()->critical($event, Scrub::keys($context));
    }

    private static function channel(): LoggerInterface
    {
        return Log::channel(config('skein.log_channel'));
    }
}
