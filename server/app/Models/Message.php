<?php

declare(strict_types=1);

namespace App\Models;

use Carbon\CarbonImmutable;
use Database\Factories\MessageFactory;
use Illuminate\Database\Eloquent\Factories\HasFactory;
use Illuminate\Database\Eloquent\Model;
use Illuminate\Database\Eloquent\Relations\BelongsTo;

/**
 * @property int $id
 * @property int $conversation_id
 * @property int|null $sender_id
 * @property string|null $client_id
 * @property int $seq display order; immutable
 * @property int $rev change cursor; rewritten on every mutation
 * @property string|null $body
 * @property string|null $album_id the sender's batch id for a multi-photo send; immutable
 * @property CarbonImmutable|null $deleted_at
 */
class Message extends Model
{
    /** @use HasFactory<MessageFactory> */
    use HasFactory;

    /**
     * `updated_at` does not exist on this table -- `edited_at` and `rev` carry that
     * information, and a second mutation timestamp would be a second thing to keep in step.
     */
    public const UPDATED_AT = null;

    protected $fillable = [
        'conversation_id',
        'sender_id',
        'sender_device_id',
        'client_id',
        'parent_message_id',
        'type',
        'body',
    ];

    protected $hidden = ['body'];

    protected function casts(): array
    {
        return [
            'seq' => 'integer',
            'rev' => 'integer',
            'created_at' => 'immutable_datetime',
            'edited_at' => 'immutable_datetime',
            'deleted_at' => 'immutable_datetime',
        ];
    }

    /*
     * DELIBERATELY NOT SoftDeletes.
     *
     * The trait's global scope would hide `deleted_at IS NOT NULL` rows from every query --
     * including the delta-sync range scan, which is exactly the query that must return
     * tombstones so peers learn about deletions. `deleted_at` here is a tombstone marker, not
     * a soft delete: the row keeps its seq forever and is never hard-deleted.
     */

    public function isDeleted(): bool
    {
        return $this->deleted_at !== null;
    }

    /** @return BelongsTo<Conversation, $this> */
    public function conversation(): BelongsTo
    {
        return $this->belongsTo(Conversation::class);
    }

    /** @return BelongsTo<User, $this> */
    public function sender(): BelongsTo
    {
        return $this->belongsTo(User::class, 'sender_id');
    }

    /** @return BelongsTo<Device, $this> */
    public function senderDevice(): BelongsTo
    {
        return $this->belongsTo(Device::class, 'sender_device_id');
    }
}
