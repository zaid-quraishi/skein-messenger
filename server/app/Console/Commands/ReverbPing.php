<?php

declare(strict_types=1);

namespace App\Console\Commands;

use Illuminate\Console\Command;
use Throwable;

class ReverbPing extends Command
{
    protected $signature = 'skein:reverb-ping
        {--timeout=10 : Seconds to wait for the handshake and subscription}
        {--channel=skein-ping : Public channel to subscribe to}';

    protected $description = 'Open a real socket to Reverb, subscribe, and exit non-zero on failure';

    /**
     * Bytes already off the wire that {@see readFrame()} has not consumed yet. See its own
     * docblock, and {@see connect()}'s, for why this exists at all.
     */
    private string $buffer = '';

    public function handle(): int
    {
        $timeout = (float) $this->option('timeout');
        $url = $this->url();

        try {
            $socket = $this->connect($url, $timeout);
        } catch (Throwable $e) {
            $this->error('reverb-ping: could not connect: '.$e->getMessage());

            return self::FAILURE;
        }

        try {
            // Reverb sends pusher:connection_established unprompted on connect.
            $established = $this->readFrame($socket, $timeout);

            if (! str_contains((string) $established, 'pusher:connection_established')) {
                $this->error('reverb-ping: no connection_established frame; got: '.substr((string) $established, 0, 200));

                return self::FAILURE;
            }

            $channel = (string) $this->option('channel');

            // A public channel needs no auth signature, which is the point: this checks the
            // transport, not the authorisation path (that has its own tests). A private
            // channel here would fail for a second reason and make the signal ambiguous.
            $this->writeFrame($socket, json_encode([
                'event' => 'pusher:subscribe',
                'data' => ['channel' => $channel],
            ], JSON_THROW_ON_ERROR));

            $ack = $this->readFrame($socket, $timeout);

            if (! str_contains((string) $ack, 'pusher_internal:subscription_succeeded')) {
                $this->error('reverb-ping: subscription not acknowledged; got: '.substr((string) $ack, 0, 200));

                return self::FAILURE;
            }
        } catch (Throwable $e) {
            $this->error('reverb-ping: '.$e->getMessage());

            return self::FAILURE;
        } finally {
            if (is_resource($socket)) {
                fclose($socket);
            }
        }

        $this->info("reverb-ping: ok ({$url})");

        return self::SUCCESS;
    }

    private function url(): string
    {
        $host = (string) config('broadcasting.connections.reverb.options.host', '127.0.0.1');
        $port = (int) config('broadcasting.connections.reverb.options.port', 8080);
        $scheme = (string) config('broadcasting.connections.reverb.options.scheme', 'http');
        $key = (string) config('broadcasting.connections.reverb.key');

        return sprintf('%s://%s:%d/app/%s?protocol=7&client=skein-ping&version=1', $scheme, $host, $port, $key);
    }

    /** @return resource */
    private function connect(string $url, float $timeout)
    {
        $parts = parse_url($url);
        $transport = ($parts['scheme'] ?? 'http') === 'https' ? 'ssl' : 'tcp';
        $host = (string) ($parts['host'] ?? '127.0.0.1');
        $port = (int) ($parts['port'] ?? ($transport === 'ssl' ? 443 : 80));

        $socket = @stream_socket_client("{$transport}://{$host}:{$port}", $errno, $error, $timeout);

        if ($socket === false) {
            throw new \RuntimeException("{$error} ({$errno})");
        }

        stream_set_timeout($socket, (int) ceil($timeout));

        $key = base64_encode(random_bytes(16));
        $path = ($parts['path'] ?? '/').(isset($parts['query']) ? '?'.$parts['query'] : '');

        fwrite($socket, implode("\r\n", [
            "GET {$path} HTTP/1.1",
            "Host: {$host}:{$port}",
            'Upgrade: websocket',
            'Connection: Upgrade',
            "Sec-WebSocket-Key: {$key}",
            'Sec-WebSocket-Version: 13',
            '', '',
        ]));

        $header = $this->readHandshakeResponse($socket, $timeout);

        if (! str_contains($header, '101')) {
            throw new \RuntimeException('upgrade refused: '.strtok($header, "\r\n"));
        }

        return $socket;
    }

    private function readHandshakeResponse($socket, float $timeout): string
    {
        $deadline = microtime(true) + $timeout;
        $response = '';

        while (! str_contains($response, "\r\n\r\n")) {
            if (microtime(true) > $deadline) {
                throw new \RuntimeException('timed out waiting for the upgrade response');
            }

            $chunk = fread($socket, 1024);

            if ($chunk === false || $chunk === '') {
                throw new \RuntimeException('connection closed during the upgrade handshake');
            }

            $response .= $chunk;
        }

        $terminator = strpos($response, "\r\n\r\n");
        $this->buffer = substr($response, $terminator + 4);

        return substr($response, 0, $terminator);
    }

    /**
     * Reads exactly `$length` bytes, `$this->buffer` first and the socket only once the buffer
     * is spent -- the seam that keeps `connect()`'s leftover bytes (see its docblock) from
     * being read twice or dropped once.
     *
     * @param  resource  $socket
     */
    private function readBuffered($socket, int $length): string
    {
        if ($this->buffer === '') {
            $chunk = fread($socket, $length);

            return $chunk === false ? '' : $chunk;
        }

        $take = substr($this->buffer, 0, $length);
        $this->buffer = substr($this->buffer, strlen($take));

        if (strlen($take) === $length) {
            return $take;
        }

        $rest = fread($socket, $length - strlen($take));

        return $take.($rest === false ? '' : $rest);
    }

    /** @param  resource  $socket */
    private function readFrame($socket, float $timeout): ?string
    {
        $deadline = microtime(true) + $timeout;

        while (microtime(true) < $deadline) {
            $header = $this->readBuffered($socket, 2);

            if (strlen($header) < 2) {
                usleep(20_000);

                continue;
            }

            $length = ord($header[1]) & 0x7F;

            if ($length === 126) {
                $length = unpack('n', $this->readBuffered($socket, 2))[1];
            } elseif ($length === 127) {
                $length = unpack('J', $this->readBuffered($socket, 8))[1];
            }

            $payload = '';

            while (strlen($payload) < $length) {
                $chunk = $this->readBuffered($socket, $length - strlen($payload));

                if ($chunk === '') {
                    break;
                }

                $payload .= $chunk;
            }

            return $payload;
        }

        return null;
    }

    /** @param  resource  $socket */
    private function writeFrame($socket, string $payload): void
    {
        $mask = random_bytes(4);
        $length = strlen($payload);

        // Client frames must be masked; an unmasked one is a protocol error and Reverb closes
        // the connection.
        $header = chr(0x81);
        $header .= match (true) {
            $length < 126 => chr(0x80 | $length),
            $length < 65536 => chr(0x80 | 126).pack('n', $length),
            default => chr(0x80 | 127).pack('J', $length),
        };

        fwrite($socket, $header.$mask.($payload ^ str_pad('', $length, $mask)));
    }
}
