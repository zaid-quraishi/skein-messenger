<?php

declare(strict_types=1);

namespace App\Support;

use App\Exceptions\ApiException;

final class Envelope
{
    /**
     * A frame the server originates: an ack, or a broadcast.
     *
     * `$d` takes a `\stdClass` for a frame with an empty payload. PHP's `json_encode([])`
     * writes `[]`, a JSON array, and both clients drop a frame whose `d` is not an object
     * before they read its type -- silently, with every test that fakes the event still green.
     * `new \stdClass()` encodes as `{}`. A non-empty associative array encodes as an object
     * already, so every other frame passes an array as before.
     *
     * @param  array<string, mixed>|\stdClass  $d
     * @return array<string, mixed>
     */
    public static function server(string $t, int|string|null $cid, array|\stdClass $d): array
    {
        return [
            'v' => (int) config('skein.protocol_version'),
            't' => $t,
            'cid' => $cid === null ? null : (string) $cid,
            'd' => $d,
        ];
    }

    /**
     * The path parameter is authoritative and a mismatched body `cid` is a 422 rather than a
     * silent preference for one of them. The redundancy is accepted deliberately -- one codec
     * for both carriers -- but a client that disagrees with itself is a client bug worth
     * surfacing, not routing around.
     *
     * @throws ApiException 422 validation_failed
     */
    public static function assertCid(int|string $pathId, mixed $bodyCid): void
    {
        if ($bodyCid === null || $bodyCid === '') {
            return;
        }

        if ((string) $bodyCid !== (string) $pathId) {
            throw ApiException::validation(['cid' => ['mismatch']]);
        }
    }
}
