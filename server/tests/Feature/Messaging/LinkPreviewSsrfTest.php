<?php

declare(strict_types=1);

use App\Jobs\FanOutMessage;
use App\Jobs\SendPushNotification;
use App\Jobs\UnfurlLink;
use App\Support\SafeUrlFetcher;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Process;
use Illuminate\Support\Facades\Queue;
use Illuminate\Support\Facades\Storage;
use Tests\Support\Sweeps;
use Tests\Support\Unfurl;

/*
 * Link previews -- the SSRF guard
 *
 * A suite of its own, because this is the part of the change where being 95% right is being
 * wrong. Everything here asserts against `SafeUrlFetcher`'s real guards: `Tests\Support\Unfurl`
 * replaces only the DNS lookup and the socket, so the scheme allowlist, the address filter, the
 * redirect loop, the deadline and the byte counter under test are the ones that ship.
 */

/**
 * Every address and scheme the guard must refuse, with what each one is.
 *
 * A `dns` entry means the HOSTNAME is innocent and its resolution is not: that case exists
 * because filtering names is worthless, and it is the one that proves the filter runs on the
 * resolved address rather than on the string a user typed.
 *
 * @return array<string, array{0: string, 1: array<string, list<string>>}>
 */
dataset('refused urls', [
    'loopback by literal' => ['http://127.0.0.1:6379/', []],
    'cloud metadata' => ['http://169.254.169.254/latest/meta-data/', []],
    'private range' => ['http://10.0.0.5/', []],
    'ipv6 loopback' => ['http://[::1]/', []],
    // The launder: a v6 address whose last four bytes are 127.0.0.1, which an IPv4-only check
    // never sees.
    'ipv4-mapped ipv6 loopback' => ['http://[::ffff:127.0.0.1]/', []],
    'file scheme' => ['file:///etc/passwd', []],
    'gopher scheme' => ['gopher://127.0.0.1:6379/_INFO', []],
    // `evil.example.com` resolves to the metadata address exactly as well as the literal does.
    // This is the whole reason the filter takes an address.
    'hostname resolving to a private address' => [
        'http://intranet.example.com/', ['intranet.example.com' => ['10.1.2.3']],
    ],
    'hostname resolving to the metadata address' => [
        'http://harmless.example.com/', ['harmless.example.com' => ['169.254.169.254']],
    ],
    // A public answer beside a private one: the SET is refused, not merely the address that
    // would have been dialled.
    'hostname resolving to a public AND a private address' => [
        'http://mixed.example.com/', ['mixed.example.com' => [Unfurl::PUBLIC_ADDRESS, '127.0.0.1']],
    ],
]);

beforeEach(function (): void {
    Queue::fake([UnfurlLink::class, FanOutMessage::class, SendPushNotification::class]);
    Storage::fake(config('skein.media.disk'));
});

it('makes no request and writes no row', function (string $url, array $dns) {
    $fetcher = Unfurl::install();
    $fetcher->dns = $dns;

    // Registered anyway, so that a guard which let the request through would produce a REAL
    // preview and fail loudly rather than passing by accident on an unreachable host.
    $fetcher->page($url, Unfurl::html('Should never be fetched', 'Nor described'));

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $ack = send($ravi, $cid, "have a look at {$url}")->assertStatus(201);

    $revBefore = (int) DB::table('conversations')->find($cid)->last_rev;

    Unfurl::run((int) $ack->json('d.message_id'));

    expect($fetcher->requests)->toBe([])
        ->and(DB::table('link_previews')->count())->toBe(0)
        // The message is delivered exactly as any other message is.
        ->and((int) DB::table('conversations')->find($cid)->last_rev)->toBe($revBefore)
        ->and(DB::table('messages')->find((int) $ack->json('d.message_id'))->deleted_at)->toBeNull();
})->with('refused urls');

it('refuses a redirect to a private address after a public first hop', function () {
    // THE case a first-hop-only guard passes: hop one is a genuine public host that answers
    // `302 Location: http://127.0.0.1/`.
    $fetcher = Unfurl::install()
        ->redirect('https://shortener.example.com/abc', 'http://127.0.0.1:6379/')
        ->page('http://127.0.0.1:6379/', Unfurl::html('Inside the network', 'Secrets'));

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'https://shortener.example.com/abc')->json('d.message_id');

    $revBefore = (int) DB::table('conversations')->find($cid)->last_rev;

    Unfurl::run($id);

    // ONE request -- the legitimate first hop -- and the second never attempted, because the
    // loop re-ran the address filter over the attacker's new choice instead of letting a
    // client library take the hop unseen.
    expect($fetcher->requests)->toHaveCount(1)
        ->and($fetcher->requests[0]['url'])->toBe('https://shortener.example.com/abc')
        ->and(DB::table('link_previews')->count())->toBe(0)
        ->and((int) DB::table('conversations')->find($cid)->last_rev)->toBe($revBefore);
});

it('refuses a redirect chain longer than the cap', function () {
    $fetcher = Unfurl::install();

    // One more hop than `preview.max_redirects` allows, every one of them public and perfectly
    // innocent: the bound is the bound.
    $hops = (int) config('skein.preview.max_redirects') + 1;

    for ($hop = 0; $hop < $hops; $hop++) {
        $fetcher->redirect("https://example.com/hop{$hop}", 'https://example.com/hop'.($hop + 1));
    }

    $fetcher->page("https://example.com/hop{$hops}", Unfurl::html('Too far away'));

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'https://example.com/hop0')->json('d.message_id');

    Unfurl::run($id);

    expect(DB::table('link_previews')->count())->toBe(0)
        ->and($fetcher->requests)->toHaveCount((int) config('skein.preview.max_redirects') + 1);
});

it('aborts a body that exceeds the cap while declaring a small Content-Length', function () {
    $max = (int) config('skein.preview.max_bytes');

    // The case a `Content-Length`-trusting reader passes: the header says twelve bytes, the
    // socket delivers four megabytes, and nothing in the fetcher ever reads the header.
    $chunk = str_repeat('a', 262_144);
    $chunks = array_fill(0, intdiv($max, strlen($chunk)) * 2 + 4, $chunk);

    $fetcher = Unfurl::install()->respond(
        'https://enormous.example.com/',
        200,
        ['content-type' => 'text/html', 'content-length' => '12'],
        $chunks,
    );

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'https://enormous.example.com/')->json('d.message_id');

    $revBefore = (int) DB::table('conversations')->find($cid)->last_rev;

    Unfurl::run($id);

    expect(DB::table('link_previews')->count())->toBe(0)
        ->and((int) DB::table('conversations')->find($cid)->last_rev)->toBe($revBefore);
});

it('refuses an og:image pointing inside the network without losing the preview', function () {
    $fetcher = Unfurl::install()
        ->page(
            'https://example.com/post',
            Unfurl::html('Legitimate page', 'Legitimate description', 'http://169.254.169.254/latest/meta-data/'),
        )
        ->image('http://169.254.169.254/latest/meta-data/', 'not really an image');

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'https://example.com/post')->json('d.message_id');

    Unfurl::run($id);

    $preview = DB::table('link_previews')->where('message_id', $id)->first();

    // The image is fetched under the SAME rules as the page -- a page that passed the filter
    // says nothing about where its image points -- and the refusal is not fatal.
    expect($fetcher->hosts())->toBe(['example.com'])
        ->and($preview->title)->toBe('Legitimate page')
        ->and($preview->image_key)->toBeNull()
        ->and(Storage::disk(config('skein.media.disk'))->allFiles('link'))->toBe([]);
});

it('refuses bytes that are not an image whatever the Content-Type claimed', function () {
    Unfurl::install()
        ->page('https://example.com/post', Unfurl::html('Titled', 'Described', 'https://cdn.example.com/hero.jpg'))
        // A perfect `image/jpeg` header over an HTML body: the header is attacker-controlled
        // and the `finfo` sniff is the trust boundary.
        ->image('https://cdn.example.com/hero.jpg', '<html><body>not an image at all</body></html>');

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'https://example.com/post')->json('d.message_id');

    Unfurl::run($id);

    expect(DB::table('link_previews')->where('message_id', $id)->first()->image_key)->toBeNull()
        ->and(Storage::disk(config('skein.media.disk'))->allFiles('link'))->toBe([]);
});

it('tells the sender nothing that distinguishes a refusal from a page with no metadata', function () {
    $fetcher = Unfurl::install()
        ->page('https://ordinary.example.com/', '<!doctype html><html><head></head><body>bare</body></html>')
        ->page('http://127.0.0.1:6379/', Unfurl::html('Inside', 'the network'));

    $fetcher->dns = ['intranet.example.com' => ['10.1.2.3']];
    $fetcher->page('http://intranet.example.com/', Unfurl::html('Inside', 'the network'));

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $acks = [];

    foreach (['https://ordinary.example.com/', 'http://127.0.0.1:6379/', 'http://intranet.example.com/'] as $url) {
        $ack = send($ravi, $cid, "look: {$url}")->assertStatus(201);

        Unfurl::run((int) $ack->json('d.message_id'));

        $acks[] = $ack;
    }

    $shapes = array_map(static fn ($ack): array => array_keys($ack->json('d')), $acks);

    expect(array_unique($shapes, SORT_REGULAR))->toHaveCount(1)
        ->and(array_unique(array_map(static fn ($ack): int => $ack->status(), $acks)))->toHaveCount(1)
        ->and(DB::table('link_previews')->count())->toBe(0);

    $batch = batchFor(sync($ravi), $cid);

    foreach ($batch['messages'] as $message) {
        expect($message)->not->toHaveKey('link_preview');
    }
});

it('writes no URL path, title or description to the event log', function () {
    Unfurl::install()
        ->page(
            'https://example.com/reset?token=SUPERSECRETTOKEN',
            Unfurl::html('A Title Nobody May Log', 'A description nobody may log'),
        );

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = (int) send($ravi, $cid, 'https://example.com/reset?token=SUPERSECRETTOKEN')->json('d.message_id');

    $log = Sweeps::logDuring(function () use ($id): void {
        Unfurl::run($id);
        Unfurl::run($id);
    });

    // The full URL is USER CONTENT and routinely carries a token in a path or a query; the
    // title and description are third-PARTY TEXT and can carry anything at all.
    expect($log)->not->toContain('SUPERSECRETTOKEN')
        ->not->toContain('/reset')
        ->not->toContain('A Title Nobody May Log')
        ->not->toContain('A description nobody may log')
        ->toContain('preview.unfurled')
        ->toContain('example.com');
});

it('refuses every reserved range and every mapped form of one, and admits an ordinary public address', function () {
    $denied = [
        '127.0.0.1', '127.10.20.30', '::1',
        '10.0.0.5', '172.16.9.9', '192.168.1.1', 'fd00::1',
        '169.254.169.254', 'fe80::1',
        '0.0.0.0', '::',
        '224.0.0.1', 'ff02::1',
        '240.0.0.1', '255.255.255.255',
        '100.64.0.1', '198.18.0.1',
        // Every one of the above, laundered through the IPv4-mapped form.
        '::ffff:127.0.0.1', '::ffff:169.254.169.254', '::ffff:10.0.0.5', '::ffff:192.168.1.1',
        // Fails closed: an answer no resolver should ever give is refused rather than
        // admitted.
        'not-an-address', '',
    ];

    foreach ($denied as $address) {
        expect(SafeUrlFetcher::denied($address))->toBeTrue("{$address} must be refused");
    }

    foreach ([Unfurl::PUBLIC_ADDRESS, '8.8.8.8', '2606:2800:220:1:248:1893:25c8:1946'] as $address) {
        expect(SafeUrlFetcher::denied($address))->toBeFalse("{$address} must be allowed");
    }
});

it('pins the connection to the address it vetted', function () {
    $fetcher = Unfurl::install();
    $fetcher->dns = ['example.com' => ['203.0.113.9', '93.184.216.34']];

    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $fetcher->page('https://example.com/post', Unfurl::html('Never'));

    Unfurl::run((int) send($ravi, $cid, 'https://example.com/post')->json('d.message_id'));

    expect($fetcher->requests)->toBe([]);

    // With a clean resolution, the socket is handed exactly the vetted address.
    $fetcher->dns = ['example.com' => [Unfurl::PUBLIC_ADDRESS]];
    $fetcher->requests = [];

    Unfurl::run((int) send($ravi, $cid, 'again https://example.com/post')->json('d.message_id'));

    expect($fetcher->requests)->toHaveCount(1)
        ->and($fetcher->requests[0]['address'])->toBe(Unfurl::PUBLIC_ADDRESS)
        ->and($fetcher->requests[0]['host'])->toBe('example.com');
});

it('brackets an IPv6 address for cURL and leaves IPv4 bare', function () {
    expect(SafeUrlFetcher::connectTo(80, '93.184.216.34'))->toBe('::93.184.216.34:80')
        ->and(SafeUrlFetcher::connectTo(443, '2606:2800:220:1:248:1893:25c8:1946'))
        ->toBe('::[2606:2800:220:1:248:1893:25c8:1946]:443');
});

it('refuses the IPv6 forms that carry an IPv4 address inside them', function (string $address) {
    expect(SafeUrlFetcher::denied($address))->toBeTrue();
})->with([
    'NAT64 of 127.0.0.1' => '64:ff9b::7f00:1',
    'NAT64 of the metadata address' => '64:ff9b::a9fe:a9fe',
    'NAT64 local-use prefix' => '64:ff9b:1::7f00:1',
    '6to4 of 10.0.0.5' => '2002:a00:5::1',
    'Teredo' => '2001:0:7f00:1::1',
    'site-local' => 'fec0::1',
]);

/*
| One host, one spelling. PHP, the resolver and cURL each parse the URL, and they
| disagree about encoded and non-ASCII hosts: cURL decodes `%31` to `1`. The address
| of one name was then checked and a different name was connected to.
*/

it('never resolves or requests a host whose spelling is ambiguous', function (string $url) {
    $fetcher = Unfurl::install()
        ->page($url, Unfurl::html('Should never be fetched'))
        ->redirect('https://example.com/away', $url);

    expect($fetcher->fetch($url, ['text/html']))->toBeNull()
        ->and($fetcher->requests)->toBe([]);

    // The same host behind a redirect: only the first hop is requested.
    expect($fetcher->fetch('https://example.com/away', ['text/html']))->toBeNull()
        ->and($fetcher->hosts())->toBe(['example.com']);
})->with([
    'percent-encoded digit' => 'http://127-0-0-%31.8-8-8-8.sslip.io:9999/',
    'percent-encoded dot' => 'http://127%2e0.0.1/',
    'short IPv4' => 'http://127.1/',
    'decimal IPv4' => 'http://2130706433/',
    'hexadecimal IPv4' => 'http://0x7f000001/',
    'IPv4 in circled digits' => 'http://①②⑦.⓪.⓪.①/',
    'IPv4 in full-width digits' => 'http://１２７.0.0.1/',
    'IPv6 with a zone' => 'http://[fe80::1%25eth0]/',
    'a user before the host' => 'http://example.com@public.example.net/',
    'an empty label' => 'http://example..com/',
]);

it('asks DNS and the server for the punycode form of an international name', function () {
    $fetcher = Unfurl::install();
    $fetcher->dns = ['xn--exmple-cua.com' => ['93.184.216.34'], 'exämple.com' => ['127.0.0.1']];
    $fetcher->page('https://xn--exmple-cua.com/Weg?q=1', Unfurl::html('Beispiel'));

    expect($fetcher->fetch('https://EXÄMPLE.com./Weg?q=1#teil', ['text/html']))->not->toBeNull()
        ->and($fetcher->requests)->toBe([[
            'url' => 'https://xn--exmple-cua.com/Weg?q=1',
            'host' => 'xn--exmple-cua.com',
            'address' => '93.184.216.34',
        ]]);
});

/*
| Everything above replaces the socket, so none of it can see what cURL does with the
| address it is given. This one has a real server, and names that resolve nowhere: the
| request arrives only if cURL connects to the given address and looks nothing up.
*/
it('connects to the vetted address however the URL spells the host', function () {
    $root = sys_get_temp_dir().'/skein-ssrf-'.bin2hex(random_bytes(4));
    mkdir($root);
    file_put_contents($root.'/index.html', 'reached');

    $probe = stream_socket_server('tcp://127.0.0.1:0');
    $port = (int) substr(strrchr((string) stream_socket_get_name($probe, false), ':'), 1);
    fclose($probe);

    $server = Process::start([PHP_BINARY, '-S', "127.0.0.1:{$port}", '-t', $root]);

    try {
        $deadline = microtime(true) + 10;
        while (! @fsockopen('127.0.0.1', $port) && microtime(true) < $deadline) {
            usleep(20_000);
        }

        $socket = new class extends SafeUrlFetcher
        {
            public function get(string $url, string $host, int $port): string
            {
                $body = '';
                $this->transfer($url, $host, $port, '127.0.0.1', 5.0, function (string $chunk) use (&$body): bool {
                    $body .= $chunk;

                    return true;
                });

                return $body;
            }
        };

        foreach (['plain.invalid', 'enc%6fded.invalid', 'exämple.invalid', 'UPPER.invalid', 'dot.invalid.'] as $host) {
            expect($socket->get("http://{$host}:{$port}/", $host, $port))->toBe('reached', $host);
        }

        // And a proxy in the environment does not get to make the connection instead.
        putenv('http_proxy=http://127.0.0.1:1');
        expect($socket->get("http://plain.invalid:{$port}/", 'plain.invalid', $port))->toBe('reached');
    } finally {
        putenv('http_proxy');
        $server->stop();
        unlink($root.'/index.html');
        rmdir($root);
    }
});
