<?php

declare(strict_types=1);

namespace App\Models;

use Illuminate\Database\Eloquent\Relations\BelongsTo;
use Laravel\Sanctum\PersonalAccessToken as SanctumPersonalAccessToken;

/**
 * Sanctum's token model, extended with the device link.
 *
 * Sanctum already hydrates this model on every authenticated request, so
 * `$request->user()->currentAccessToken()->device_id` costs zero extra queries -- and every
 * send needs it for messages.sender_device_id. Storing the link the other way round
 * (devices.token_id) would cost a lookup per request on the hottest path in the system.
 *
 * Registered via Sanctum::usePersonalAccessTokenModel() in App\Providers\AppServiceProvider.
 *
 * @property int|null $device_id
 */
class PersonalAccessToken extends SanctumPersonalAccessToken
{
    protected $fillable = [
        'name',
        'token',
        'abilities',
        'expires_at',
        'device_id',
    ];

    /** @return BelongsTo<Device, $this> */
    public function device(): BelongsTo
    {
        return $this->belongsTo(Device::class);
    }
}
