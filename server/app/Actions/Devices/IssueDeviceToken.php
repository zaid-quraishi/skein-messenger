<?php

declare(strict_types=1);

namespace App\Actions\Devices;

use App\Models\Device;
use App\Models\User;

final class IssueDeviceToken
{
    public function handle(User $user, Device $device): string
    {
        // Exactly one token per device, carrying the device link so the send path can read
        // sender_device_id with no extra query.
        $new = $user->createToken('device:'.$device->id);
        $new->accessToken->forceFill(['device_id' => $device->id])->save();

        return $new->plainTextToken;
    }
}
