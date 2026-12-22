<?php

declare(strict_types=1);

namespace App\Support;

/**
 * One operator-supplied env line turned into the digest list `assetlinks.json` publishes.
 *
 * It was those four lines, and they carried a failure worth a name: `array_filter` PRESERVES
 * KEYS, so a list with an empty entry in the middle — a trailing comma, a doubled one, exactly
 * what an operator pasting from a console produces — keeps a HOLE. A holed PHP array encodes as
 * a JSON object rather than an array, and Android's verifier rejects that silently. The site
 * stays up, the file looks plausible, and https deep links simply never verify.
 */
final class CertDigests
{
    /** @return list<string> */
    public static function parse(?string $line): array
    {
        $digests = array_map(
            static fn (string $digest): string => strtoupper(trim($digest)),
            explode(',', (string) $line),
        );

        /*
         * `array_values` is the assertion, not tidiness. Without it a holed array encodes as
         * `{"0":"AB:CD…"}` and Android reads no digests at all.
         */
        return array_values(array_filter(
            $digests,
            static fn (string $digest): bool => $digest !== '',
        ));
    }
}
