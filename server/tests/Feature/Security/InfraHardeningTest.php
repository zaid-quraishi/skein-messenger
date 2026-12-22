<?php

declare(strict_types=1);

function securityRepoFile(string $relativePath): string
{
    return (string) file_get_contents(dirname(__DIR__, 4).'/'.$relativePath);
}

it('keeps coturn from relaying to private, internal and own addresses', function () {
    $conf = securityRepoFile('infra/coturn.conf');
    $active = collect(preg_split('/\R/', $conf))
        ->map(fn (string $l) => trim($l))
        ->reject(fn (string $l) => $l === '' || str_starts_with($l, '#'))
        ->values()
        ->all();

    foreach ([
        'no-tcp-relay',
        'no-multicast-peers',
        'no-cli',
        'denied-peer-ip=0.0.0.0-0.255.255.255',
        'denied-peer-ip=10.0.0.0-10.255.255.255',
        'denied-peer-ip=100.64.0.0-100.127.255.255',
        'denied-peer-ip=127.0.0.0-127.255.255.255',
        'denied-peer-ip=169.254.0.0-169.254.255.255',
        'denied-peer-ip=172.16.0.0-172.31.255.255',
        'denied-peer-ip=192.0.0.0-192.0.0.255',
        'denied-peer-ip=192.168.0.0-192.168.255.255',
        'denied-peer-ip=198.18.0.0-198.19.255.255',
        'denied-peer-ip=240.0.0.0-255.255.255.255',
        'denied-peer-ip=::1',
        'denied-peer-ip=::ffff:0:0-::ffff:ffff:ffff',
        'denied-peer-ip=fc00::-fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff',
        'denied-peer-ip=fe80::-febf:ffff:ffff:ffff:ffff:ffff:ffff:ffff',
    ] as $line) {
        expect($active)->toContain($line);
    }

    expect($active)->not->toContain('denied-peer-ip=::');

    // The relay's own public address is denied as a peer too. A single public IPv4 address
    // (not a range) in the deny list.
    expect(collect($active)->contains(fn (string $l) => preg_match('/\Adenied-peer-ip=\d+\.\d+\.\d+\.\d+\z/', $l) === 1))
        ->toBeTrue();
});

it('binds the dev Postgres and Redis to loopback only', function () {
    $compose = securityRepoFile('docker-compose.yml');

    preg_match_all('/^\s*-\s*"([^"]+:\d+)"\s*$/m', $compose, $m);
    $published = collect($m[1])->filter(fn (string $p) => preg_match('/:(5432|6379)\z/', $p) === 1)->values();

    expect($published)->not->toBeEmpty();

    foreach ($published as $port) {
        expect($port)->toStartWith('127.0.0.1:');
    }
});
