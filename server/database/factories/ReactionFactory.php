<?php

declare(strict_types=1);

namespace Database\Factories;

use App\Models\Message;
use App\Models\User;
use Illuminate\Database\Eloquent\Factories\Factory;

class ReactionFactory extends Factory
{
    public function definition(): array
    {
        return [
            'message_id' => Message::factory(),
            'user_id' => User::factory(),
            'emoji' => '👍',
            'created_at' => now(),
        ];
    }

    public function forMessage(Message $message): static
    {
        return $this->state(fn () => ['message_id' => $message->id]);
    }

    public function by(User $user): static
    {
        return $this->state(fn () => ['user_id' => $user->id]);
    }

    public function withEmoji(string $emoji): static
    {
        return $this->state(fn () => ['emoji' => $emoji]);
    }
}
