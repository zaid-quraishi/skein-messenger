<?php

declare(strict_types=1);

namespace App\Support;

/**
 * Message content must never reach a log line, an exception context, a Sentry breadcrumb, or an
 * FCM payload -- and conversations.last_message_preview is a body fragment living in a hot,
 * frequently-dumped row, so it counts as body.
 *
 * One scrub list, two callers: Sentry's before_send (config/sentry.php) and the application's
 * own structured event lines (App\Support\EventLog).
 */
final class Scrub
{
    /**
     * GROWN BY HAND, and every entry has to earn its place: a name on this list is dropped from
     * every log line, every Sentry context and every query string in the application, so a name
     * that also carries triage value costs more than it protects (`ContentLeakTest` pins
     * `mime`, `blurhash` and `filename` OUT of it for exactly that reason).
     *
     * `body` and `text` are message content by definition, `preview` because
     * `conversations.last_message_preview` is a body fragment in a hot row.
     *
     * @var list<string>
     */
    public const FORBIDDEN = ['body', 'preview', 'text', 'note', 'draft'];

    /**
     * Recursively drop any key on the forbidden list, at any depth.
     *
     * @param  array<array-key, mixed>  $data
     * @return array<array-key, mixed>
     */
    public static function keys(array $data): array
    {
        foreach ($data as $key => $value) {
            if (is_string($key) && in_array(strtolower($key), self::FORBIDDEN, true)) {
                unset($data[$key]);

                continue;
            }

            if (is_array($value)) {
                $data[$key] = self::keys($value);
            }
        }

        return $data;
    }
}
