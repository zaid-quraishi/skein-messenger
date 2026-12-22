<?php

declare(strict_types=1);

namespace App\Models;

use Carbon\CarbonImmutable;
use Database\Factories\ReactionFactory;
use Illuminate\Database\Eloquent\Factories\HasFactory;
use Illuminate\Database\Eloquent\Model;
use Illuminate\Database\Eloquent\Relations\BelongsTo;

/**
 * One row per (message, user). The pair IS the identity -- there is no `id`.
 *
 * @property int $message_id
 * @property int $user_id
 * @property string $emoji NFC-normalised, 1-64 bytes; see App\Support\EmojiNormaliser
 * @property CarbonImmutable $created_at sort key only -- never serialised
 */
class Reaction extends Model
{
    /** @use HasFactory<ReactionFactory> */
    use HasFactory;

    /**
     * Composite primary key (message_id, user_id), the same shape `Participant` carries.
     * Eloquent cannot express one, so key inference is switched off: every write to this table
     * goes through an explicit statement in an Action, and route-model binding never resolves
     * a reaction.
     */
    public $incrementing = false;

    /**
     * Every mutation of a reaction row is terminal -- set once, replace, or delete -- so
     * `created_at` carries the whole story. Without this constant Eloquent would write a
     * column that does not exist on every save.
     */
    public const UPDATED_AT = null;

    protected $table = 'reactions';

    protected $primaryKey = null;

    protected $keyType = 'string';

    protected $fillable = [
        'message_id',
        'user_id',
        'emoji',
    ];

    protected function casts(): array
    {
        return [
            'message_id' => 'integer',
            'user_id' => 'integer',
            'created_at' => 'immutable_datetime',
        ];
    }

    /** @return BelongsTo<Message, $this> */
    public function message(): BelongsTo
    {
        return $this->belongsTo(Message::class);
    }

    /** @return BelongsTo<User, $this> */
    public function user(): BelongsTo
    {
        return $this->belongsTo(User::class);
    }
}
