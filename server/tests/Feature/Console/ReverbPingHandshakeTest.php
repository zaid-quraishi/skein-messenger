<?php

declare(strict_types=1);

use App\Console\Commands\ReverbPing;

/** A single unmasked WebSocket text frame (server -> client frames are never masked). */
function wsFrame(string $payload): string
{
    $length = strlen($payload);

    if ($length > 125) {
        throw new RuntimeException('fixture payload too long for a one-byte length frame');
    }

    return chr(0x81).chr($length).$payload;
}

it('keeps the bytes read past the handshake terminator for readFrame() to consume', function () {
    [$reverb, $client] = stream_socket_pair(STREAM_PF_UNIX, STREAM_SOCK_STREAM, STREAM_IPPROTO_IP);
    // `connect()`'s own `stream_set_timeout()`, reproduced here so that a regression which
    // drops the buffer entirely blocks for 3s and fails (readFrame()'s deadline loop then sees
    // a real `fread()` timeout) rather than hanging the test runner forever waiting on bytes
    // that will never arrive a second time.
    stream_set_timeout($client, 3);

    $established = json_encode(['event' => 'pusher:connection_established', 'data' => '{}'], JSON_THROW_ON_ERROR);

    // The HTTP upgrade response AND the frame, in ONE write -- this is the same-read arrival
    // the bug depended on.
    fwrite($reverb, implode("\r\n", [
        'HTTP/1.1 101 Switching Protocols',
        'Upgrade: websocket',
        'Connection: Upgrade',
        '', '',
    ]).wsFrame($established));

    $command = new ReverbPing;
    $readHandshake = new ReflectionMethod($command, 'readHandshakeResponse');
    $readFrame = new ReflectionMethod($command, 'readFrame');

    $header = $readHandshake->invoke($command, $client, 2.0);

    expect($header)->toContain('101 Switching Protocols')
        // The terminator itself must not leak into the header the caller checks
        // `str_contains(..., '101')` against.
        ->not->toContain("\r\n\r\n");

    // The frame arrived in the SAME write as the header above, and was never re-sent -- if it
    // survived only in a local variable inside readHandshakeResponse() (the bug), this call
    // has nothing left to read and returns null after the 2s timeout rather than the payload.
    $frame = $readFrame->invoke($command, $client, 2.0);

    expect($frame)->toBe($established);

    fclose($reverb);
    fclose($client);
});

it('falls back to the socket once the buffered bytes are spent', function () {
    [$reverb, $client] = stream_socket_pair(STREAM_PF_UNIX, STREAM_SOCK_STREAM, STREAM_IPPROTO_IP);
    stream_set_timeout($client, 3);

    $established = json_encode(['event' => 'pusher:connection_established'], JSON_THROW_ON_ERROR);
    $ack = json_encode(['event' => 'pusher_internal:subscription_succeeded'], JSON_THROW_ON_ERROR);

    // Header + first frame together, as above; the SECOND frame is written separately,
    // standing in for a later, genuinely distinct socket read.
    fwrite($reverb, implode("\r\n", [
        'HTTP/1.1 101 Switching Protocols',
        'Upgrade: websocket',
        'Connection: Upgrade',
        '', '',
    ]).wsFrame($established));

    $command = new ReverbPing;
    $readHandshake = new ReflectionMethod($command, 'readHandshakeResponse');
    $readFrame = new ReflectionMethod($command, 'readFrame');

    $readHandshake->invoke($command, $client, 2.0);

    expect($readFrame->invoke($command, $client, 2.0))->toBe($established);

    // The buffer is now empty; a second frame written AFTER must come from the socket, proving
    // readBuffered() falls through correctly rather than replaying stale bytes or getting
    // stuck expecting more buffer.
    fwrite($reverb, wsFrame($ack));

    expect($readFrame->invoke($command, $client, 2.0))->toBe($ack);

    fclose($reverb);
    fclose($client);
});
