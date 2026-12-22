<?php

declare(strict_types=1);

namespace App\Models;

use Carbon\CarbonImmutable;
use Database\Factories\AttachmentFactory;
use Illuminate\Database\Eloquent\Factories\HasFactory;
use Illuminate\Database\Eloquent\Model;
use Illuminate\Database\Eloquent\Relations\BelongsTo;

/**
 * @property int $id
 * @property int|null $message_id null until the send that references it binds
 * @property int $uploader_id
 * @property string $upload_key client-minted, unique per uploader
 * @property string $kind image|video|document|voice, decided from the bytes
 * @property string|null $storage_key nulled by eviction, never rewritten
 * @property string|null $thumb_key outlives storage_key on purpose
 * @property int $size bytes of the STORED original; what the budget sums
 * @property string|null $filename sanitised on ingest; a LABEL that decides nothing
 * @property bool $animated true for a GIF or animated WebP walked by AnimatedImage
 * @property CarbonImmutable|null $evicted_at set inseparably from clearing storage_key
 */
class Attachment extends Model
{
    /** @use HasFactory<AttachmentFactory> */
    use HasFactory;

    /**
     * The table has no `updated_at`: every mutation of an attachment row is terminal (bind
     * once, evict once) and `created_at` is the eviction sort key. Without this constant
     * Eloquent would write a column that does not exist on every save.
     */
    public const UPDATED_AT = null;

    protected $fillable = [
        'message_id',
        'uploader_id',
        'upload_key',
        'kind',
        'storage_key',
        'thumb_key',
        'mime',
        'size',
        'width',
        'height',
        'duration_ms',
        'blurhash',
        // Sanitised by `Text::filename()` before it reaches here, once, on ingest -- never on
        // render. Mass-assignable because the value the INSERT writes is the sanitiser's
        // output and never the request's.
        'filename',
        'animated',
        'borderless',
    ];

    /**
     * `storage_key` and `thumb_key` are excluded from every array/JSON/log cast, for the reason
     * `conversations.last_message_preview` is: a row like this reaches a log line or an
     * exception context far more often than anyone intends, and a storage key is the one field
     * on the table that names where a user's photograph physically lives.
     *
     * @var list<string>
     */
    protected $hidden = ['storage_key', 'thumb_key'];

    protected function casts(): array
    {
        return [
            'size' => 'integer',
            'width' => 'integer',
            'height' => 'integer',
            'duration_ms' => 'integer',
            'animated' => 'boolean',
            'borderless' => 'boolean',
            'created_at' => 'immutable_datetime',
            'evicted_at' => 'immutable_datetime',
        ];
    }

    /**
     * True once the original has been reclaimed by the budget sweep. This is the boolean the
     * wire carries -- never `evicted_at` itself, because the client renders one of exactly two
     * states and has no use for the timestamp.
     */
    public function isEvicted(): bool
    {
        return $this->evicted_at !== null;
    }

    /** @return BelongsTo<Message, $this> */
    public function message(): BelongsTo
    {
        return $this->belongsTo(Message::class);
    }

    /** @return BelongsTo<User, $this> */
    public function uploader(): BelongsTo
    {
        return $this->belongsTo(User::class, 'uploader_id');
    }
}
