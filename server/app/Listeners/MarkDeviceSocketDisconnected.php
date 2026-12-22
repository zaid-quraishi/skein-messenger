<?php

declare(strict_types=1);

namespace App\Listeners;

use App\Support\SocketPresence;
use Laravel\Reverb\Events\ChannelRemoved;

final class MarkDeviceSocketDisconnected
{
    public function handle(ChannelRemoved $event): void
    {
        $deviceId = SocketPresence::deviceIdFromChannel($event->channel->name());

        if ($deviceId !== null) {
            SocketPresence::disconnected($deviceId);
        }
    }
}
