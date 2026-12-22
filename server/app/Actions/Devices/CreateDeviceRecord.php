<?php

declare(strict_types=1);

namespace App\Actions\Devices;

use App\Models\Device;
use App\Models\User;
use Carbon\CarbonImmutable;

final class CreateDeviceRecord
{
    public function __construct(private readonly RegisterPushToken $pushTokens) {}

    /**
     * @param  array{name?: string|null, platform: string, push_token?: string|null}  $descriptor
     */
    public function handle(User $user, array $descriptor): Device
    {
        $now = CarbonImmutable::now();

        $device = new Device;
        $device->forceFill([
            'user_id' => $user->id,
            'name' => $this->name($descriptor['name'] ?? null),
            'platform' => $descriptor['platform'],
            'push_token' => null,
            'last_seen_at' => $now,
            'created_at' => $now,
            'updated_at' => $now,
        ])->save();

        $pushToken = $descriptor['push_token'] ?? null;

        if (is_string($pushToken) && $pushToken !== '') {
            $this->pushTokens->handle($device, $pushToken);
        }

        return $device;
    }

    /**
     * A blank submitted name gets a non-empty default rather than an empty string:
     * `devices.name` is NOT NULL and a device list of blanks is unusable. Over-length names
     * are rejected as 422 by the request, never silently truncated here.
     *
     * ONE bound and ONE default for both creation causes, because they are one method: a
     * pairing that proposes a 200-character name is refused by its own request exactly as a
     * verification is, and a pairing that proposes nothing gets the same 'Unnamed device' a
     * verification gets.
     */
    private function name(?string $submitted): string
    {
        $trimmed = trim((string) $submitted);

        return $trimmed === '' ? 'Unnamed device' : $trimmed;
    }
}
