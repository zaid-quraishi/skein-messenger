<?php

declare(strict_types=1);

namespace App\Support;

use Sentry\Breadcrumb;
use Sentry\Event;

/**
 * Sentry's `before_send` hook, as a static method rather than a closure in config/sentry.php.
 *
 * That is not a style choice: the production image runs `php artisan config:cache`, which
 * var_export()s the whole config array, and a Closure is not exportable -- a closure there
 * fails the build with "Call to undefined method Closure::__set_state()". A static-method
 * callable string is both `callable` and exportable.
 */
final class SentryScrubber
{
    public static function handle(Event $event): ?Event
    {
        $event->setExtra(Scrub::keys($event->getExtra()));

        foreach ($event->getContexts() as $name => $context) {
            if (is_array($context)) {
                $event->setContext($name, self::context($context));
            }
        }

        $request = $event->getRequest();

        if ($request !== []) {
            if (isset($request['data']) && is_array($request['data'])) {
                $request['data'] = Scrub::keys($request['data']);
            }

            /*
             * The QUERY STRING, and it is not the same vector as `data`.
             *
             * `Scrub::keys()` covers the request BODY, which is where every write path carries
             * content. `GET /api/v1/search` carries it in the URL instead -- and Sentry's own
             * RequestIntegration attaches the query string unconditionally, in two places:
             *
             *     'url'          => (string) $request->getUri()   // query included
             *     'query_string' => $request->getUri()->getQuery()
             */
            if (isset($request['query_string']) && is_string($request['query_string'])) {
                $request['query_string'] = self::scrubQuery($request['query_string']);
            }

            if (isset($request['url']) && is_string($request['url'])) {
                $request['url'] = self::scrubUrl($request['url']);
            }

            $event->setRequest($request);
        }

        // Laravel log lines become breadcrumbs, so a stray Log::info('...', ['body' => ...])
        // would arrive here as metadata.
        $event->setBreadcrumb(array_map(
            static fn (Breadcrumb $crumb): Breadcrumb => new Breadcrumb(
                $crumb->getLevel(),
                $crumb->getType(),
                $crumb->getCategory(),
                $crumb->getMessage(),
                Scrub::keys($crumb->getMetadata()),
                $crumb->getTimestamp(),
            ),
            $event->getBreadcrumbs(),
        ));

        return $event;
    }

    /**
     * `Scrub::keys()`, but never an empty result for a context that held something: the SDK's
     * `setContext()` ignores an empty array, which would leave the unscrubbed original in place.
     *
     * @param  array<array-key, mixed>  $context
     * @return array<array-key, mixed>
     */
    private static function context(array $context): array
    {
        $scrubbed = Scrub::keys($context);

        return $scrubbed === [] && $context !== [] ? ['scrubbed' => true] : $scrubbed;
    }

    /**
     * A URL with any forbidden query parameter removed, path and every other parameter left
     * exactly as they were -- so "which route blew up, with which conversation id" is still
     * answerable at 2am.
     */
    private static function scrubUrl(string $url): string
    {
        $split = explode('?', $url, 2);

        if (count($split) === 1) {
            return $url;
        }

        $query = self::scrubQuery($split[1]);

        return $query === '' ? $split[0] : $split[0].'?'.$query;
    }

    /**
     * Drops rather than redacts, for `Scrub::keys()`'s reason: a placeholder is a value, and a
     * value is a thing a later reader has to decide whether to trust. Nothing is lost -- the
     * route already says the request was a search, and `text` is mandatory on it.
     *
     * The name is compared after URL-decoding and after stripping any `[…]` suffix, so `text`,
     * `text%5B%5D` and `text[0]` are one rule rather than three that a future writer has to
     * notice.
     */
    private static function scrubQuery(string $query): string
    {
        if ($query === '') {
            return $query;
        }

        return implode('&', array_filter(
            explode('&', $query),
            static function (string $pair): bool {
                $name = urldecode(explode('=', $pair, 2)[0]);
                $name = (string) preg_replace('/\[.*$/', '', $name);

                return ! in_array(mb_strtolower($name), Scrub::FORBIDDEN, true);
            },
        ));
    }
}
