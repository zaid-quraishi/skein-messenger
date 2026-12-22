<?php

declare(strict_types=1);

namespace App\Support;

use App\Models\Device;
use App\Models\User;
use Carbon\CarbonImmutable;

/**
 * The public shape of a user and a device.
 *
 * Both models hide their sensitive columns from array casts already; these presenters are
 * allow-lists on top, so adding a column to a table can never silently add it to an API
 * response. In particular `devices.push_token` and the Sanctum token value appear in no
 * payload built here.
 */
final class Present
{
    /**
     * @return array{username: string|null, display_name: string|null, avatar_url: string|null, deleted?: true}
     */
    public static function identity(object $row): array
    {
        if ($row->deleted_at === null) {
            return [
                'username' => $row->username,
                'display_name' => $row->display_name,
                'avatar_url' => $row->avatar_url,
            ];
        }

        return [
            'username' => null,
            'display_name' => null,
            'avatar_url' => null,
            'deleted' => true,
        ];
    }

    /** The one `deleted_at !== null` test, shared by every reader of it. */
    public static function deleted(object $row): bool
    {
        return $row->deleted_at !== null;
    }

    /**
     * @return array{id: int, username: string|null, display_name: string|null, avatar_url: string|null, about: string|null}
     */
    public static function user(User $user): array
    {
        // `presence_visibility` is deliberately absent from both shapes: a value stating that a
        // user hides their presence is itself the disclosure the setting prevents. It rides
        // `GET /me/presence-visibility`, which answers only its owner.
        $identity = self::identity($user);

        return [
            'id' => (int) $user->id,
            'username' => $identity['username'],
            'display_name' => $identity['display_name'],
            'avatar_url' => $identity['avatar_url'],
            'about' => self::deleted($user) ? null : $user->about,
            ...(isset($identity['deleted']) ? ['deleted' => true] : []),
        ];
    }

    /** @return array<string, mixed> */
    public static function device(Device $device, bool $current = false): array
    {
        return [
            'id' => (int) $device->id,
            'name' => $device->name,
            'platform' => $device->platform,
            'last_seen_at' => $device->last_seen_at?->toIso8601ZuluString('millisecond'),
            'created_at' => $device->created_at?->toIso8601ZuluString('millisecond'),
            'current' => $current,
        ];
    }

    public static function stamp(mixed $value): ?string
    {
        if ($value === null) {
            return null;
        }

        return CarbonImmutable::parse((string) $value)->toIso8601ZuluString('millisecond');
    }
}
