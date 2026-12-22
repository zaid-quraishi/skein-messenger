<?php

declare(strict_types=1);

namespace App\Models;

use Carbon\CarbonImmutable;
use Database\Factories\DeviceFactory;
use Illuminate\Database\Eloquent\Factories\HasFactory;
use Illuminate\Database\Eloquent\Model;
use Illuminate\Database\Eloquent\Relations\BelongsTo;

/**
 * @property int $id
 * @property int $user_id
 * @property string|null $push_token
 * @property CarbonImmutable|null $socket_connected_at
 * @property CarbonImmutable $last_seen_at
 * @property CarbonImmutable|null $revoked_at
 */
class Device extends Model
{
    /** @use HasFactory<DeviceFactory> */
    use HasFactory;

    protected $fillable = [
        'user_id',
        'name',
        'platform',
        'push_token',
        'last_seen_at',
    ];

    /**
     * The push token is a credential that can wake this device. It never appears in a device
     * listing, a log line or any serialised payload.
     *
     * @var list<string>
     */
    protected $hidden = ['push_token'];

    protected function casts(): array
    {
        return [
            'socket_connected_at' => 'immutable_datetime',
            'last_seen_at' => 'immutable_datetime',
            'revoked_at' => 'immutable_datetime',
            'created_at' => 'immutable_datetime',
            'updated_at' => 'immutable_datetime',
        ];
    }

    /** @return BelongsTo<User, $this> */
    public function user(): BelongsTo
    {
        return $this->belongsTo(User::class);
    }

    public function isActive(): bool
    {
        return $this->revoked_at === null;
    }
}
