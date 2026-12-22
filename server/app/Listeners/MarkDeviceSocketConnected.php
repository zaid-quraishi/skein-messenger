<?php

declare(strict_types=1);

namespace App\Listeners;

use App\Support\SocketPresence;
use Laravel\Reverb\Events\ChannelCreated;

/**
 * Runs INSIDE the `reverb:start` process (Reverb dispatches its events in-process; there is no
 * outbound webhook in v1 -- see SocketPresence's header). Each device subscribes to its own
 * `private-device.{id}` channel, so that channel coming into existence IS the device's socket
 * connecting.
 *
 * Auto-discovered by the handle() type-hint; no manual registration.
 */
final class MarkDeviceSocketConnected
{
    public function handle(ChannelCreated $event): void
    {
        $deviceId = SocketPresence::deviceIdFromChannel($event->channel->name());

        if ($deviceId !== null) {
            SocketPresence::connected($deviceId);
        }
    }
}
