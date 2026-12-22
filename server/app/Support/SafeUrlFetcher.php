<?php

declare(strict_types=1);

namespace App\Support;

use CurlHandle;

/**
 * The one outbound request this server makes to an address a user chose.
 *
 * Whoever sends a link controls the URL, the DNS answers, every redirect and the whole
 * response. They want to reach what only the server can reach (cloud metadata, Postgres, Redis),
 * to scan that network through it, to read what comes back in a preview card, or to tie up a
 * worker. The guards, numbered as they are referred to below:
 *
 *  1. Only `http` and `https`, as an allowlist.
 *  2. Redirects are followed here, one at a time, and every hop passes every guard again.
 *  3. The host is reduced to one plain ASCII spelling, resolved once, and refused if any of its
 *     addresses is private. cURL is then told which address to connect to and looks nothing up,
 *     so neither a second DNS answer nor a different reading of the URL can change the target.
 *  4. The body is counted as it arrives and cut off at the limit. `Content-Length` is not read.
 *  5. One deadline covers the whole operation, redirects included.
 *  6. No cookies, credentials or client certificate are ever sent.
 *
 * Every refusal is the same `null`. A caller that could tell "blocked" from "no preview" could
 * be used to ask which internal addresses answer.
 *
 * Not `final`: tests replace `resolve()` and `transfer()`, and nothing else.
 */
class SafeUrlFetcher
{
    /**
     * Sent so an operator reading their access log can tell what this is and why. It is not a
     * defence and is not treated as one.
     */
    private const USER_AGENT = 'SkeinLinkPreview/1.0 (+link preview fetcher)';

    private const CONNECT_TIMEOUT_MS = 2000;

    /**
     * The address ranges refused after resolution, each with what it defends. This function
     * takes an ADDRESS and never a name, which is the whole point: filtering the hostname is
     * worthless, because `evil.example.com` resolves to `169.254.169.254` exactly as well as
     * the literal does, and an attacker owns the zone either way.
     *
     * IPv4-mapped IPv6 forms of every one of these are covered by the unwrap in `denied()`
     * rather than by entries here, so `::ffff:127.0.0.1` cannot launder a loopback address past
     * an IPv4-only check.
     *
     * @var array<string, string> CIDR => what refusing it defends
     */
    private const DENIED = [
        // "This network". Also what a bare `0` or `0x0` in a URL host resolves to on some
        // stacks, which is a classic loopback alias.
        '0.0.0.0/8' => 'unspecified / this-network',
        '10.0.0.0/8' => 'private -- the host\'s own LAN and every service on it',
        '100.64.0.0/10' => 'carrier-grade NAT -- routable to the provider, not to the internet',
        '127.0.0.0/8' => 'loopback -- Postgres, Redis, Reverb, and every other local port',
        // The one that matters most on a cloud host, and the reason link-local is on this list
        // at all.
        '169.254.0.0/16' => 'link-local -- CONTAINS 169.254.169.254, THE CLOUD METADATA ADDRESS',
        '172.16.0.0/12' => 'private -- the default Docker bridge range lives here',
        '192.0.0.0/24' => 'IETF protocol assignments',
        '192.0.2.0/24' => 'TEST-NET-1',
        '192.168.0.0/16' => 'private -- home and office LANs',
        '198.18.0.0/15' => 'benchmarking',
        '198.51.100.0/24' => 'TEST-NET-2',
        '203.0.113.0/24' => 'TEST-NET-3',
        '224.0.0.0/4' => 'multicast -- one request becomes many, to hosts nobody named',
        '240.0.0.0/4' => 'reserved, and the 255.255.255.255 broadcast address inside it',
        '::/128' => 'unspecified',
        '::1/128' => 'loopback',
        'fc00::/7' => 'unique local -- IPv6\'s private range',
        'fe80::/10' => 'link-local -- IPv6\'s half of the metadata problem',
        'ff00::/8' => 'multicast',
        // IPv6 forms that carry an IPv4 address inside them. A translator or a
        // tunnel on the way turns them back into it, private ranges included.
        '64:ff9b::/96' => 'NAT64',
        '64:ff9b:1::/48' => 'NAT64, local-use prefix',
        '2002::/16' => '6to4',
        '2001::/32' => 'Teredo',
        'fec0::/10' => 'site-local -- deprecated, still routed by some networks',
    ];

    /**
     * @param  list<string>  $accept  base content types the caller will take;
     *                                anything else is a refusal like any other
     * @return array{url: string, mime: string, body: string}|null
     */
    public function fetch(string $url, array $accept): ?array
    {
        // Guard 5. ONE deadline for the whole operation, taken before anything else happens,
        // so the redirect chain cannot buy itself more time by being longer.
        $deadline = microtime(true) + (float) config('skein.preview.timeout_seconds');
        $maxBytes = (int) config('skein.preview.max_bytes');
        $maxRedirects = (int) config('skein.preview.max_redirects');

        for ($hop = 0; $hop <= $maxRedirects; $hop++) {
            $target = self::parse($url);

            if ($target === null) {
                return null;
            }

            // From here on `$url` is the one parse() rebuilt around the host it checked.
            [$url, $host, $port] = $target;

            // Guard 3. Resolve HERE, refuse the resolved set HERE, and connect to what
            // survived -- one step, so nothing can change between the check and the
            // connection.
            $address = $this->pin($host);

            if ($address === null) {
                return null;
            }

            $remaining = $deadline - microtime(true);

            if ($remaining <= 0) {
                return null;
            }

            /*
             * Guard 4. The byte counter lives HERE, outside the transport, and
             * `Content-Length` is not among the things it consults. Reset per hop, because a
             * redirect's body is discarded and must not count against the body that follows
             * it.
             */
            $body = '';
            $sink = static function (string $chunk) use (&$body, $maxBytes): bool {
                $body .= $chunk;

                return strlen($body) <= $maxBytes;
            };

            $response = $this->transfer($url, $host, $port, $address, $remaining, $sink);

            if ($response === null) {
                return null;
            }

            $location = $response['headers']['location'] ?? null;

            if ($response['status'] >= 300 && $response['status'] < 400 && $location !== null) {
                // Guard 2. The hop is taken by THIS loop, so the next pass re-runs the scheme
                // allowlist and the address filter over the attacker's new choice. Guard 6
                // rides along: `$url` is the only thing carried forward, so no header, cookie
                // or credential crosses the hop.
                $next = self::absolutise($location, $url);

                if ($next === null) {
                    return null;
                }

                $url = $next;

                continue;
            }

            if ($response['status'] !== 200) {
                return null;
            }

            $mime = self::baseType($response['headers']['content-type'] ?? '');

            if (! in_array($mime, $accept, true)) {
                return null;
            }

            return ['url' => $url, 'mime' => $mime, 'body' => $body];
        }

        // The chain outlived its cap. One more refusal shaped exactly like the others.
        return null;
    }

    public static function denied(string $ip): bool
    {
        $packed = @inet_pton($ip);

        if ($packed === false) {
            return true;
        }

        foreach (self::DENIED as $cidr => $_reason) {
            if (self::within($packed, $cidr)) {
                return true;
            }
        }

        /*
         * The mapped-address launder, and the reason this is an unwrap rather than seventeen
         * more entries.
         */
        if (strlen($packed) === 16 && str_starts_with($packed, str_repeat("\x00", 10))) {
            $marker = substr($packed, 10, 2);

            if ($marker === "\xff\xff" || $marker === "\x00\x00") {
                return self::denied(inet_ntop(substr($packed, 12)) ?: '');
            }
        }

        return false;
    }

    /**
     * Guard 1 and the host, in one place, so a caller cannot reach the network with a URL this
     * never inspected.
     *
     * The URL is REBUILT around the checked host. Three parsers read a URL here (PHP's, the
     * resolver's and cURL's) and they disagree about encoded and non-ASCII hosts: cURL decodes
     * `%31` to `1` where PHP keeps it, which was once enough to vet one name and connect to
     * another. Handing cURL only the plain ASCII name that was vetted leaves nothing to
     * disagree about.
     *
     * @return array{string, string, int}|null the URL to request, its host (no
     *                                         brackets) and its port
     */
    private static function parse(string $url): ?array
    {
        $parts = @parse_url($url);

        if ($parts === false || ! isset($parts['scheme'], $parts['host'])) {
            return null;
        }

        $scheme = strtolower((string) $parts['scheme']);

        // The ALLOWLIST. `file:`, `gopher:`, `ftp:`, `data:`, `dict:` and every scheme cURL
        // ever grows are refused by not being one of two.
        if ($scheme !== 'http' && $scheme !== 'https') {
            return null;
        }

        // `http://name@host/` is a way to disguise a host, never a public page.
        if (isset($parts['user']) || isset($parts['pass'])) {
            return null;
        }

        $host = self::host((string) $parts['host']);

        if ($host === null) {
            return null;
        }

        $port = (int) ($parts['port'] ?? ($scheme === 'https' ? 443 : 80));

        $rebuilt = $scheme.'://'.(str_contains($host, ':') ? "[{$host}]" : $host)
            .(isset($parts['port']) ? ':'.$port : '')
            .($parts['path'] ?? '')
            .(isset($parts['query']) ? '?'.$parts['query'] : '');

        return [$rebuilt, $host, $port];
    }

    /**
     * The host in the one spelling everything after this uses: an IP literal, or
     * a lower-case ASCII name. Anything else is refused rather than repaired.
     */
    private static function host(string $raw): ?string
    {
        // `parse_url` keeps the brackets on an IPv6 literal. The resolver and the
        // address filter both need the address without them.
        $literal = trim($raw, '[]');

        if (filter_var($literal, FILTER_VALIDATE_IP) !== false) {
            return $literal;
        }

        $host = $raw;

        // An international name becomes its punycode form, which is what DNS holds.
        if (preg_match('/[^\x00-\x7F]/', $host) === 1) {
            $host = (string) idn_to_ascii($host, IDNA_NONTRANSITIONAL_TO_ASCII, INTL_IDNA_VARIANT_UTS46);
        }

        $host = strtolower(rtrim($host, '.'));

        // No `%`, no space, no bracket, no empty label.
        if (strlen($host) > 253 || preg_match('/^[a-z0-9_-]+(\.[a-z0-9_-]+)*$/', $host) !== 1) {
            return null;
        }

        // `127.1`, `2130706433` and `0x7f000001` are addresses to cURL and names to
        // PHP. No real domain ends in a number, so every such host is refused. A
        // plain IPv4 address written in non-ASCII digits lands here as well.
        if (preg_match('/(^|\.)([0-9]+|0x[0-9a-f]*)$/', $host) === 1) {
            return null;
        }

        return $host;
    }

    /**
     * Resolve, refuse, and return the address to connect to (guard 3).
     *
     * The whole resolved set is refused if ANY member of it is denied, not merely the address
     * chosen to connect to. A zone an attacker owns may answer with a public address and a
     * private one in the same response, and a "pick the first allowed one" rule would happily
     * connect to the public address while telling us nothing about which one a retry, a second
     * worker or cURL's own ordering would have taken. Refusing the set is one line and removes
     * the question.
     */
    private function pin(string $host): ?string
    {
        $addresses = $this->resolve($host);

        if ($addresses === []) {
            return null;
        }

        foreach ($addresses as $address) {
            if (self::denied($address)) {
                return null;
            }
        }

        return $addresses[0];
    }

    /**
     * SEAM ONE. The DNS lookup, replaceable by the suite.
     *
     * A literal address short-circuits, because there is nothing to look up and
     * `dns_get_record` on `127.0.0.1` is a query for a hostname that happens to look like an
     * address. It is still filtered by the caller.
     *
     * @return list<string>
     */
    protected function resolve(string $host): array
    {
        if (filter_var($host, FILTER_VALIDATE_IP) !== false) {
            return [$host];
        }

        $records = @dns_get_record($host, DNS_A | DNS_AAAA) ?: [];

        return array_values(array_filter(array_map(
            static fn (array $record): ?string => $record['ip'] ?? $record['ipv6'] ?? null,
            $records,
        )));
    }

    /**
     * The one `CURLOPT_CONNECT_TO` entry: whatever host and port the URL names,
     * connect to this address.
     *
     * The empty host and port at the front match every request. An entry that
     * named the host (as `CURLOPT_RESOLVE` needs) applies only while cURL spells
     * it the same way, and silently falls back to a second DNS lookup when it
     * does not. An IPv6 address must be bracketed, or its colons read as
     * separators.
     */
    public static function connectTo(int $port, string $address): string
    {
        $wire = str_contains($address, ':') ? "[{$address}]" : $address;

        return "::{$wire}:{$port}";
    }

    /**
     * SEAM TWO. One HTTP round trip to `$address`, with `$sink` fed every chunk as it arrives
     * and the transfer aborted the moment it answers `false`.
     *
     * Everything security-relevant that can live outside this method does: the scheme check,
     * the address filter, the redirect decision, the byte counter and the deadline are all in
     * `fetch()`, so replacing this method in a test replaces a socket and not a guard.
     *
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
        $curl = curl_init();

        if (! $curl instanceof CurlHandle) {
            return null;
        }

        $headers = [];

        curl_setopt_array($curl, [
            CURLOPT_URL => $url,
            /*
             * Guard 3's teeth. cURL connects to `$address` -- the one already
             * vetted -- while the URL's own host is still used for SNI, for
             * certificate verification and for the `Host` header. It makes no DNS
             * lookup, so there is nothing for anyone to rebind.
             */
            CURLOPT_CONNECT_TO => [self::connectTo($port, $address)],
            // A proxy named in the environment would do its own lookup.
            CURLOPT_PROXY => '',
            // Guard 2. Never cURL's job.
            CURLOPT_FOLLOWLOCATION => false,
            // Guard 1, restated to the library, so no redirect target and no URL-parsing
            // disagreement can reach a third protocol.
            CURLOPT_PROTOCOLS => CURLPROTO_HTTP | CURLPROTO_HTTPS,
            // Guard 5. Milliseconds, because what is left of the deadline is rarely a whole
            // number of seconds.
            CURLOPT_TIMEOUT_MS => max(1, (int) round($timeout * 1000)),
            CURLOPT_CONNECTTIMEOUT_MS => min(self::CONNECT_TIMEOUT_MS, max(1, (int) round($timeout * 1000))),
            CURLOPT_USERAGENT => self::USER_AGENT,
            CURLOPT_HTTPHEADER => ['Accept: text/html,application/xhtml+xml,image/*'],
            /*
             * Guard 6. Nothing is set that could carry an identity, and the defaults that
             * could are turned off explicitly rather than trusted: no cookie engine is ever
             * enabled (so `CURLOPT_COOKIEFILE` and `CURLOPT_COOKIEJAR` are absent and there is
             * no jar to send), no `.netrc` is consulted, and no credentials survive a redirect
             * -- which is doubly true here because the redirect is a fresh handle built by the
             * loop in `fetch()`.
             */
            CURLOPT_NETRC => CURL_NETRC_IGNORED,
            CURLOPT_UNRESTRICTED_AUTH => false,
            CURLOPT_HEADERFUNCTION => static function ($_handle, string $line) use (&$headers): int {
                $parts = explode(':', $line, 2);

                if (count($parts) === 2) {
                    $headers[strtolower(trim($parts[0]))] = trim($parts[1]);
                }

                return strlen($line);
            },
            /*
             * Guard 4. Returning anything other than the chunk's own length aborts the
             * transfer with `CURLE_WRITE_ERROR`, which is how the cap is enforced DURING the
             * read rather than after buffering -- the bytes past the bound are never accepted,
             * so a body claiming to be twelve bytes and sending ten gigabytes stops at one
             * megabyte.
             */
            CURLOPT_WRITEFUNCTION => static fn ($_handle, string $chunk): int => $sink($chunk) ? strlen($chunk) : -1,
        ]);

        $ok = curl_exec($curl);
        $status = (int) curl_getinfo($curl, CURLINFO_RESPONSE_CODE);

        curl_close($curl);

        // A cURL-level failure -- timeout, TLS, connection refused, or our own size abort --
        // is a refusal like every other refusal.
        return $ok === false ? null : ['status' => $status, 'headers' => $headers];
    }

    /**
     * A `Location` may be relative, scheme-relative or absolute, and a client that only
     * handled the absolute case would follow a relative redirect nowhere while an attacker's
     * server watched which one it took.
     */
    private static function absolutise(string $location, string $base): ?string
    {
        $location = trim($location);

        if ($location === '') {
            return null;
        }

        if (preg_match('~^[a-z][a-z0-9+.\-]*://~i', $location) === 1) {
            return $location;
        }

        $parts = @parse_url($base);

        if ($parts === false || ! isset($parts['scheme'], $parts['host'])) {
            return null;
        }

        $origin = $parts['scheme'].'://'.$parts['host'].(isset($parts['port']) ? ':'.$parts['port'] : '');

        if (str_starts_with($location, '//')) {
            return $parts['scheme'].':'.$location;
        }

        if (str_starts_with($location, '/')) {
            return $origin.$location;
        }

        $path = (string) ($parts['path'] ?? '/');

        return $origin.substr($path, 0, (int) strrpos($path, '/') + 1).$location;
    }

    /**
     * `text/html; charset=utf-8` is `text/html`. The parameters are the page's business and
     * never the allowlist's.
     */
    private static function baseType(string $header): string
    {
        return strtolower(trim(explode(';', $header, 2)[0]));
    }

    /**
     * Prefix comparison on the PACKED address, so an IPv4 range never matches an IPv6 one by
     * accident and the arithmetic is bytes rather than string shapes.
     */
    private static function within(string $packed, string $cidr): bool
    {
        [$network, $bits] = explode('/', $cidr);

        $networkPacked = (string) inet_pton($network);

        if (strlen($networkPacked) !== strlen($packed)) {
            return false;
        }

        $bits = (int) $bits;
        $whole = intdiv($bits, 8);
        $remainder = $bits % 8;

        if (substr($packed, 0, $whole) !== substr($networkPacked, 0, $whole)) {
            return false;
        }

        if ($remainder === 0) {
            return true;
        }

        $mask = 0xFF << (8 - $remainder) & 0xFF;

        return (ord($packed[$whole]) & $mask) === (ord($networkPacked[$whole]) & $mask);
    }
}
