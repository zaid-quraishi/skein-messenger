<?php

declare(strict_types=1);

namespace Database\Factories;

use App\Models\Conversation;
use App\Models\Message;
use App\Models\User;
use Illuminate\Database\Eloquent\Factories\Factory;
use Illuminate\Support\Str;

class MessageFactory extends Factory
{
    public function definition(): array
    {
        return [
            'conversation_id' => Conversation::factory(),
            'sender_id' => User::factory(),
            'sender_device_id' => null,
            'client_id' => (string) Str::uuid(),
            'parent_message_id' => null,
            'seq' => 1,
            'rev' => 1,
            'type' => 'text',
            'body' => fake()->sentence(),
            'created_at' => now(),
            'edited_at' => null,
            'deleted_at' => null,
        ];
    }

    public function at(int $seq, ?int $rev = null): static
    {
        return $this->state(fn () => ['seq' => $seq, 'rev' => $rev ?? $seq]);
    }

    public function edited(): static
    {
        return $this->state(fn (array $attributes) => [
            'edited_at' => now(),
            'rev' => (int) ($attributes['rev'] ?? 1) + 1,
        ]);
    }

    /**
     * messages_deleted_has_no_body means the body has to go with the tombstone, so the two can
     * never be set apart.
     */
    public function deleted(): static
    {
        return $this->state(fn (array $attributes) => [
            'deleted_at' => now(),
            'body' => null,
            'rev' => (int) ($attributes['rev'] ?? 1) + 1,
        ]);
    }

    /**
     * messages_system_is_unattributed: a system message has no sender, no device and no
     * client_id, which is what keeps it outside the dedupe rule.
     */
    public function system(string $body = 'conversation created'): static
    {
        return $this->state(fn () => [
            'type' => 'system',
            'sender_id' => null,
            'sender_device_id' => null,
            'client_id' => null,
            'body' => $body,
        ]);
    }
}
