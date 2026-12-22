<?php

declare(strict_types=1);

namespace Database\Factories;

use App\Models\Attachment;
use App\Models\Message;
use App\Models\User;
use Illuminate\Database\Eloquent\Factories\Factory;
use Illuminate\Support\Str;

class AttachmentFactory extends Factory
{
    public function definition(): array
    {
        $uuid = (string) Str::uuid();

        return [
            // Unbound: an attachment exists before the message that references it, for as long
            // as it takes the sender's outbox to drain.
            'message_id' => null,
            'uploader_id' => User::factory(),
            'upload_key' => (string) Str::uuid(),
            'kind' => 'image',
            // att/{ab}/{uuid} and its sibling att/{ab}/{uuid}.t -- the shard is two hex
            // characters of the RANDOM uuid, never of the row id.
            'storage_key' => self::key($uuid),
            'thumb_key' => self::key($uuid).'.t',
            'mime' => 'image/jpeg',
            'size' => 486_112,
            'width' => 2048,
            'height' => 2731,
            'duration_ms' => null,
            'blurhash' => 'LEHV6nWB2yk8pyo0adR*',
            'evicted_at' => null,
            'created_at' => now(),
        ];
    }

    public function image(): static
    {
        return $this->state(fn () => [
            'kind' => 'image',
            'mime' => 'image/jpeg',
            'width' => 2048,
            'height' => 2731,
            'duration_ms' => null,
            'blurhash' => 'LEHV6nWB2yk8pyo0adR*',
        ]);
    }

    /** Visual *and* timed: the only kind that needs dimensions and a duration. */
    public function video(): static
    {
        return $this->state(fn () => [
            'kind' => 'video',
            'mime' => 'video/mp4',
            'size' => 8_400_000,
            'width' => 1920,
            'height' => 1080,
            'duration_ms' => 12_000,
            'blurhash' => 'LEHV6nWB2yk8pyo0adR*',
        ]);
    }

    /**
     * No dimensions, no BlurHash, no thumbnail: a voice note has no visual, and the upload
     * path refuses one that supplies either.
     */
    public function voice(): static
    {
        return $this->state(fn () => [
            'kind' => 'voice',
            'mime' => 'audio/ogg',
            'size' => 220_000,
            'width' => null,
            'height' => null,
            'duration_ms' => 90_000,
            'blurhash' => null,
            'thumb_key' => null,
        ]);
    }

    public function document(): static
    {
        return $this->state(fn () => [
            'kind' => 'document',
            'mime' => 'application/pdf',
            'size' => 1_200_000,
            'width' => null,
            'height' => null,
            'duration_ms' => null,
            'blurhash' => null,
            'thumb_key' => null,
        ]);
    }

    /** The default, stated explicitly where a test's subject is the unbound case. */
    public function unbound(): static
    {
        return $this->state(fn () => ['message_id' => null]);
    }

    public function boundTo(Message $message): static
    {
        return $this->state(fn () => ['message_id' => $message->id]);
    }

    /**
     * Both columns or neither -- `attachments_evicted_has_no_key` rejects any other
     * combination, and this state is why a test can never accidentally write one.
     *
     * `thumb_key` is untouched on purpose: eviction takes the original and leaves the picture,
     * which is what lets a conversation show a blurred image instead of a grey hole. Deletion
     * is the path that takes both.
     */
    public function evicted(): static
    {
        return $this->state(fn () => [
            'storage_key' => null,
            'evicted_at' => now(),
        ]);
    }

    private static function key(string $uuid): string
    {
        return 'att/'.substr(str_replace('-', '', $uuid), 0, 2).'/'.$uuid;
    }
}
