<?php

declare(strict_types=1);

namespace Database\Factories;

use App\Models\Conversation;
use App\Models\Participant;
use App\Models\User;
use Illuminate\Database\Eloquent\Factories\Factory;

/** @extends Factory<Participant> */
class ParticipantFactory extends Factory
{
    public function definition(): array
    {
        return [
            'conversation_id' => Conversation::factory(),
            'user_id' => User::factory(),
            'role' => 'member',
            'joined_at' => now(),
            'left_at' => null,
            'last_read_seq' => 0,
            'last_delivered_seq' => 0,
            'pinned' => false,
            'muted_until' => null,
        ];
    }

    /**
     * participants_read_implies_delivered forbids read > delivered, so a state that sets one
     * has to set the other. Making that the factory's job means a test cannot accidentally
     * seed a row the database would reject.
     */
    public function readUpTo(int $seq): static
    {
        return $this->state(fn (array $attributes) => [
            'last_read_seq' => $seq,
            'last_read_at' => now(),
            'last_delivered_seq' => max($seq, (int) ($attributes['last_delivered_seq'] ?? 0)),
            'last_delivered_at' => now(),
        ]);
    }

    public function deliveredUpTo(int $seq): static
    {
        return $this->state(fn () => [
            'last_delivered_seq' => $seq,
            'last_delivered_at' => now(),
        ]);
    }

    public function pinned(): static
    {
        return $this->state(fn () => ['pinned' => true]);
    }

    /**
     * Indefinite mute is a far-future timestamp and not a second flag, so there is exactly one
     * thing to read at query time.
     */
    public function muted(): static
    {
        return $this->state(fn () => ['muted_until' => now()->addYears(100)]);
    }
}
