<?php

declare(strict_types=1);

namespace App\Models;

use Carbon\CarbonImmutable;
use Illuminate\Database\Eloquent\Model;

/**
 * A parked send. Not a message -- it has no `seq`, no `rev`, no place in the conversation's
 * spine, and no representation in any serialiser. It becomes a message only by passing through
 * `SendMessage::handle()` at promotion, which is the single place the two worlds touch.
 *
 * `canceled_at` and `promoted_at` are two nullable stamps rather than one status, because the
 * promoter's due predicate reads both as an ABSENCE and a partial index can express that.
 * `promoted_at` means "the promoter has finished with this row", not "a message exists" -- a
 * permanently-refused send stamps it too, or the row would be due again every minute for ever.
 *
 * @property int $id
 * @property int $conversation_id
 * @property int $sender_id
 * @property int|null $sender_device_id null once the device is revoked; the schedule survives
 * @property string $client_id the sender's UUID; the promoter never regenerates it
 * @property string $type text at the API, text|media|voice at the database
 * @property string|null $body
 * @property int|null $parent_message_id
 * @property CarbonImmutable $scheduled_at
 * @property CarbonImmutable|null $canceled_at
 * @property CarbonImmutable|null $promoted_at
 * @property CarbonImmutable $created_at the PARK instant; the message's own created_at is the promotion instant
 */
class ScheduledMessage extends Model
{
    /**
     * Every mutation of a scheduled row is terminal -- park once, then cancel or promote -- so
     * the two lifecycle stamps carry the whole story. Without this constant Eloquent would
     * write a column that does not exist on every save.
     */
    public const UPDATED_AT = null;

    protected $fillable = [
        'conversation_id',
        'sender_id',
        'sender_device_id',
        'client_id',
        'type',
        'body',
        'parent_message_id',
        'scheduled_at',
    ];

    protected function casts(): array
    {
        return [
            'conversation_id' => 'integer',
            'sender_id' => 'integer',
            'sender_device_id' => 'integer',
            'parent_message_id' => 'integer',
            'scheduled_at' => 'immutable_datetime',
            'canceled_at' => 'immutable_datetime',
            'promoted_at' => 'immutable_datetime',
            'created_at' => 'immutable_datetime',
        ];
    }
}
