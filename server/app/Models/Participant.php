<?php

declare(strict_types=1);

namespace App\Models;

use Database\Factories\ParticipantFactory;
use Illuminate\Database\Eloquent\Factories\HasFactory;
use Illuminate\Database\Eloquent\Model;
use Illuminate\Database\Eloquent\Relations\BelongsTo;

/**
 * Read and delivery state live here as watermarks. There is no message_states table and there
 * must never be one.
 *
 * @property int $conversation_id
 * @property int $user_id
 * @property int $last_read_seq
 * @property int $last_delivered_seq
 * @property bool $pinned
 */
class Participant extends Model
{
    /** @use HasFactory<ParticipantFactory> */
    use HasFactory;

    /**
     * Composite primary key (conversation_id, user_id). Eloquent cannot express one, so key
     * inference is switched off: every write to this table goes through an explicit statement
     * in an Action, and route-model binding never resolves a participant.
     */
    public $incrementing = false;

    /**
     * The table has `joined_at` and `updated_at` and no `created_at` -- joining IS the
     * creation event and a second timestamp would be a second thing to keep in step. Eloquent
     * has to be told, or an insert through the model writes a column that does not exist.
     */
    public const CREATED_AT = null;

    protected $primaryKey = null;

    protected $keyType = 'string';

    protected $fillable = [
        'conversation_id',
        'user_id',
        'role',
        'pinned',
        'muted_until',
        'folder_id',
    ];

    protected function casts(): array
    {
        return [
            'joined_at' => 'immutable_datetime',
            'left_at' => 'immutable_datetime',
            'last_read_seq' => 'integer',
            'last_read_at' => 'immutable_datetime',
            'last_delivered_seq' => 'integer',
            'last_delivered_at' => 'immutable_datetime',
            'muted_until' => 'immutable_datetime',
            'archived_at' => 'immutable_datetime',
            'pinned' => 'boolean',
            'folder_id' => 'integer',
            'updated_at' => 'immutable_datetime',
        ];
    }

    /** @return BelongsTo<Conversation, $this> */
    public function conversation(): BelongsTo
    {
        return $this->belongsTo(Conversation::class);
    }

    /** @return BelongsTo<User, $this> */
    public function user(): BelongsTo
    {
        return $this->belongsTo(User::class);
    }
}
