<?php

declare(strict_types=1);

namespace App\Support;

use Random\RandomException;

/**
 * The two values a pairing session mints, and the one rule that separates them: the CODE
 * TRAVELS AND the secret does NOT.
 *
 * The code is displayed. It is the QR's payload and the string a person types, so it is short,
 * transcription-safe, and must be assumed photographed. It authorises CONFIRMATION and nothing
 * else.
 *
 * The secret is returned exactly once, held only in the memory of the client that opened the
 * session, and rendered nowhere. It authorises collection and nothing else.
 */
final class PairingCode
{
    /**
     * CROCKFORD BASE32, and it is chosen rather than invented.
     *
     * I, L, O and U are absent: the first three because 1/I/L and 0/O are the pairs a person
     * actually confuses when reading a code off a screen, and U because its absence keeps a
     * random code from spelling something the user would rather not type aloud.
     */
    public const ALPHABET = '0123456789ABCDEFGHJKMNPQRSTVWXYZ';

    public const LENGTH = 8;

    /**
     * Uniform over the alphabet from a CSPRNG, one symbol at a time. `%` is deliberately not
     * used on a random byte -- 256 happens to be a multiple of 32 so it would be unbiased
     * here, but the next person to change LENGTH or the alphabet would inherit a modulo whose
     * safety depended on a coincidence nobody wrote down.
     *
     * @throws RandomException
     */
    public static function generate(): string
    {
        $code = '';

        for ($i = 0; $i < self::LENGTH; $i++) {
            $code .= self::ALPHABET[random_int(0, strlen(self::ALPHABET) - 1)];
        }

        return $code;
    }

    /**
     * Crockford's own transcription rule, which is the half of "transcription safe" that the
     * alphabet alone does not deliver: removing O from the alphabet stops a code CONTAINING
     * one, and this is what makes a person who WROTE one still able to confirm.
     *
     * Upper-cased; I and L read as 1; O read as 0; everything that is not a symbol discarded,
     * so the display grouping (`ABCD-EFGH`), a stray space and a trailing newline from a paste
     * all confirm the same session.
     */
    public static function normalise(string $input): string
    {
        $upper = strtoupper($input);

        $stripped = (string) preg_replace('/[^0-9A-Z]/', '', $upper);

        return strtr($stripped, ['I' => '1', 'L' => '1', 'O' => '0']);
    }

    /**
     * 256 bits from a CSPRNG, hex-encoded so it survives a header, a JSON string and a URL
     * untouched. It is never rendered and never parsed -- only presented back and compared --
     * so readability buys nothing and the simplest encoding that cannot be mangled wins.
     *
     * @throws RandomException
     */
    public static function generateSecret(): string
    {
        return bin2hex(random_bytes(32));
    }

    /** sha256(code || pepper) as hex, bound to `bytea` through `decode(:hash,'hex')`. */
    public static function hashCode(string $code): string
    {
        return hash('sha256', $code.self::pepper('skein:pairing-code-pepper'));
    }

    /** sha256(secret || pepper) as hex, under a DIFFERENT domain than the code. */
    public static function hashSecret(string $secret): string
    {
        return hash('sha256', $secret.self::pepper('skein:pairing-secret-pepper'));
    }

    /**
     * Derived from APP_KEY, so a database dump alone does not permit an offline search over
     * the code space. `IssueAuthCode::pepper()`'s construction, parameterised by domain.
     */
    private static function pepper(string $domain): string
    {
        $key = (string) config('app.key');

        if (str_starts_with($key, 'base64:')) {
            $key = (string) base64_decode(substr($key, 7), true);
        }

        return hash_hmac('sha256', $domain, $key, true);
    }
}
