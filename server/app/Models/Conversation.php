<?php

declare(strict_types=1);

namespace App\Models;

use Database\Factories\ConversationFactory;
use Illuminate\Database\Eloquent\Factories\HasFactory;
use Illuminate\Database\Eloquent\Model;
use Illuminate\Database\Eloquent\Relations\HasMany;

/**
 * @property int $id
 * @property string $type
 * @property int $last_seq display ordering; advances on INSERT only
 * @property int $last_rev sync cursor; advances on INSERT, EDIT and DELETE
 * @property string|null $last_message_preview
 */
class Conversation extends Model
{
    /** @use HasFactory<ConversationFactory> */
    use HasFactory;

    protected $fillable = [
        'type',
        'title',
        'avatar_url',
        'created_by',
        'creation_key',
        'last_message_at',
        'dm_lo_user_id',
        'dm_hi_user_id',
    ];

    protected $hidden = ['last_message_preview', 'creation_key'];

    protected function casts(): array
    {
        return [
            'last_seq' => 'integer',
            'last_rev' => 'integer',
            'last_message_at' => 'immutable_datetime',
            'created_at' => 'immutable_datetime',
            'updated_at' => 'immutable_datetime',
        ];
    }

    /** @return HasMany<Participant, $this> */
    public function participants(): HasMany
    {
        return $this->hasMany(Participant::class);
    }

    /** @return HasMany<Message, $this> */
    public function messages(): HasMany
    {
        return $this->hasMany(Message::class);
    }
}
