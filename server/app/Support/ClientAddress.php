<?php

declare(strict_types=1);

namespace App\Support;

use Illuminate\Http\Request;

/**
 * Who a per-address rate limit is counted against.
 *
 * An IPv4 address is one client. An IPv6 subscriber is handed a whole /64, which is 2^64
 * addresses, so counting single IPv6 addresses limits nobody: the /64 is the client.
 */
final class ClientAddress
{
    public static function of(Request $request): string
    {
        $ip = (string) $request->ip();
        $packed = @inet_pton($ip);

        if ($packed === false || strlen($packed) !== 16) {
            return $ip;
        }

        // `::ffff:a.b.c.d` is an IPv4 client seen through an IPv6 socket.
        if (str_starts_with($packed, str_repeat("\x00", 10)."\xff\xff")) {
            return (string) inet_ntop(substr($packed, 12));
        }

        return inet_ntop(substr($packed, 0, 8).str_repeat("\x00", 8)).'/64';
    }
}
