<?php

declare(strict_types=1);

namespace App\Support;

/**
 * Username shape and the reserved list.
 *
 * The pattern is deliberately byte-identical to the `users_username_shape` CHECK in the
 * migration: three to thirty characters, ASCII letters, digits and underscores only, starting
 * with a letter, ending with a letter or digit, and no doubled underscore. Two copies of one
 * rule is a real risk, so if one changes the other must -- the database is the backstop, this
 * is the error-message path.
 */
final class Usernames
{
    /** @var list<string> */
    public const RESERVED = [
        'admin', 'administrator', 'root', 'system', 'support', 'help',
        'security', 'abuse', 'billing', 'moderator', 'official', 'staff',
        'skein', 'api', 'www', 'mail', 'postmaster', 'noreply', 'no-reply',
        'me', 'you', 'all', 'here', 'everyone', 'channel', 'null',
        'undefined', 'anonymous', 'deleted',
    ];

    public const PATTERN = '/^[A-Za-z][A-Za-z0-9_]{1,28}[A-Za-z0-9]$/';

    public static function hasValidShape(string $username): bool
    {
        return preg_match(self::PATTERN, $username) === 1
            && ! str_contains($username, '__');
    }

    public static function isReserved(string $username): bool
    {
        return in_array(mb_strtolower($username, 'UTF-8'), self::RESERVED, true);
    }
}
