<?php

declare(strict_types=1);

namespace App\Support;

use Illuminate\Support\Str;

/**
 * Where a link-preview image lives and how it is addressed -- in one place, because three files
 * need to agree about it and nothing else would keep them agreeing.
 *
 * `Jobs\UnfurlLink` writes the bytes, `MessageSerialiser` puts the URL on the wire, and
 * `LinkImageController` serves them back; a layout stated three times is a layout that drifts
 * twice.
 */
final class LinkImage
{
    /**
     * The storage prefix. NOT part of the public URL: the route names `{ab}/{uuid}` and this
     * is prepended on the way to the disk, so the wire carries no statement about where bytes
     * are kept.
     */
    public const PATH = 'link/';

    /**
     * The route constraint for `GET /link-images/{key}`, and the shape `newKey()` produces.
     *
     * `{key}` reaches a filesystem path, so the constraint is a strict allowlist of the shard
     * shape rather than anything that could admit a `..` -- and it is the same allowlist that
     * admits the one slash the shard needs.
     */
    public const KEY_PATTERN = '[0-9a-f]{2}/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}';

    /** A fresh storage key, prefix included -- what `link_previews.image_key` holds. */
    public static function newKey(): string
    {
        $uuid = (string) Str::uuid();

        return self::PATH.substr($uuid, 0, 2).'/'.$uuid;
    }

    /**
     * The absolute URL of the product's own authenticated route for a stored key, and the only
     * URL a client is ever given for a preview image.
     *
     * Never the third-party address. Hotlinking would let any page a user pasted observe the IP
     * address, the approximate location and the read time of every recipient of that message --
     * which converts a decoration into a tracking beacon aimed at a group.
     */
    public static function url(string $storageKey): string
    {
        return url('/api/v1/link-images/'.self::suffix($storageKey));
    }

    /** The `{ab}/{uuid}` half: the storage key with its prefix taken off. */
    public static function suffix(string $storageKey): string
    {
        return str_starts_with($storageKey, self::PATH)
            ? substr($storageKey, strlen(self::PATH))
            : $storageKey;
    }
}
