<?php

declare(strict_types=1);

namespace Tests\Support;

use App\Jobs\UnfurlLink;
use App\Support\SafeUrlFetcher;

/**
 * The web, as the link-preview suites need it: a DNS map, a URL table, and a record of every
 * request that reached a socket.
 *
 * `SafeUrlFetcher` has exactly two seams -- `resolve()` (the DNS lookup) and `transfer()` (one
 * HTTP round trip) -- and this overrides both and nothing else.
 */
final class Unfurl extends SafeUrlFetcher
{
    /**
     * Every `transfer()` that was REACHED, in order: the URL, the host, and the address the
     * fetcher pinned the connection to.
     *
     * @var list<array{url: string, host: string, address: string}>
     */
    public array $requests = [];

    /**
     * Hostname => resolved addresses. A host not named here resolves to a public address, so a
     * test only has to state the DNS it is actually about.
     *
     * @var array<string, list<string>>
     */
    public array $dns = [];

    /** What an unlisted host resolves to: an ordinary, public, routable address. */
    public const PUBLIC_ADDRESS = '93.184.216.34';

    /**
     * URL => the response it serves. A URL with no entry is a connection failure, which is
     * what an unreachable host looks like from here.
     *
     * @var array<string, array{status: int, headers: array<string, string>, chunks: list<string>}>
     */
    private array $routes = [];

    /** Binds the double over the real fetcher for the rest of the test. */
    public static function install(): self
    {
        $fake = new self;

        app()->instance(SafeUrlFetcher::class, $fake);

        return $fake;
    }

    /**
     * Runs the job THROUGH THE CONTAINER, so the binding above is part of what is under test
     * rather than something the suite works around.
     */
    public static function run(int $messageId): void
    {
        app()->call([new UnfurlLink($messageId), 'handle']);
    }

    /**
     * A page with the Open Graph tags a test names, and none of the ones it does not.
     * `$ogTitle = false` drops `og:title` so the `<title>` fallback is what gets exercised.
     */
    public static function html(
        ?string $title = null,
        ?string $description = null,
        ?string $image = null,
        bool $ogTitle = true,
    ): string {
        $tags = '';

        if ($title !== null) {
            $tags .= $ogTitle
                ? '<meta property="og:title" content="'.htmlspecialchars($title).'">'
                : '<title>'.htmlspecialchars($title).'</title>';
        }

        if ($description !== null) {
            $tags .= '<meta property="og:description" content="'.htmlspecialchars($description).'">';
        }

        if ($image !== null) {
            $tags .= '<meta property="og:image" content="'.htmlspecialchars($image).'">';
        }

        return '<!doctype html><html><head>'.$tags.'</head><body>hello</body></html>';
    }

    /** @param  array<string, string>  $headers */
    public function page(string $url, string $html, array $headers = []): self
    {
        return $this->respond($url, 200, ['content-type' => 'text/html; charset=utf-8'] + $headers, [$html]);
    }

    public function image(string $url, string $bytes, string $mime = 'image/jpeg'): self
    {
        return $this->respond($url, 200, ['content-type' => $mime], [$bytes]);
    }

    public function redirect(string $from, string $to, int $status = 302): self
    {
        return $this->respond($from, $status, ['location' => $to], []);
    }

    /**
     * A body delivered in several chunks, with a `Content-Length` the test chooses -- which is
     * how "declares twelve bytes and sends two megabytes" is expressed. Nothing in
     * `SafeUrlFetcher` reads that header; the bound is the counter over the chunks, and this
     * is what proves it.
     *
     * @param  array<string, string>  $headers
     * @param  list<string>  $chunks
     */
    public function respond(string $url, int $status, array $headers, array $chunks): self
    {
        $this->routes[$url] = ['status' => $status, 'headers' => $headers, 'chunks' => $chunks];

        return $this;
    }

    /** @return list<string> */
    public function hosts(): array
    {
        return array_values(array_unique(array_column($this->requests, 'host')));
    }

    /** @return list<string> */
    protected function resolve(string $host): array
    {
        if (filter_var($host, FILTER_VALIDATE_IP) !== false) {
            return [$host];
        }

        return $this->dns[$host] ?? [self::PUBLIC_ADDRESS];
    }

    /**
     * @param  callable(string): bool  $sink
     * @return array{status: int, headers: array<string, string>}|null
     */
    protected function transfer(
        string $url,
        string $host,
        int $port,
        string $address,
        float $timeout,
        callable $sink,
    ): ?array {
        // Recorded BEFORE anything else, including the "does this URL exist" lookup: the
        // suite's question is whether the guard let a connection be attempted at all, not
        // whether one succeeded.
        $this->requests[] = ['url' => $url, 'host' => $host, 'address' => $address];

        $route = $this->routes[$url] ?? null;

        if ($route === null) {
            return null;
        }

        foreach ($route['chunks'] as $chunk) {
            // `false` is the real fetcher's byte counter saying the cap is exceeded. cURL
            // aborts the transfer at that point; so does this.
            if (! $sink($chunk)) {
                return null;
            }
        }

        return ['status' => $route['status'], 'headers' => $route['headers']];
    }
}
