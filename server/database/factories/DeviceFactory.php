<?php

declare(strict_types=1);

namespace Database\Factories;

use App\Models\Device;
use App\Models\User;
use Illuminate\Database\Eloquent\Factories\Factory;
use Illuminate\Support\Str;

class DeviceFactory extends Factory
{
    public function definition(): array
    {
        return [
            'user_id' => User::factory(),
            'name' => fake()->randomElement(['Pixel 8', 'Galaxy A15', 'Redmi Note 13', 'Moto G84']),
            'platform' => 'android',
            'push_token' => 'fcm_'.Str::random(60),
            'last_seen_at' => now(),
            'socket_connected_at' => null,
            'revoked_at' => null,
        ];
    }

    /** A device that holds a live socket right now, so Presence::isLive() is true. */
    public function connected(): static
    {
        return $this->state(fn () => [
            'socket_connected_at' => now(),
            'last_seen_at' => now(),
        ]);
    }

    /**
     * Connected long enough ago that the liveness decay term has expired -- the shape that
     * must still receive a push.
     */
    public function stale(): static
    {
        return $this->state(fn () => [
            'socket_connected_at' => now()->subHour(),
            'last_seen_at' => now()->subHour(),
        ]);
    }

    /**
     * devices_revoked_has_no_push_token forces the token to null, so a revoked state that kept
     * one would not insert at all.
     */
    public function revoked(): static
    {
        return $this->state(fn () => [
            'revoked_at' => now(),
            'push_token' => null,
            'socket_connected_at' => null,
        ]);
    }

    public function withoutPushToken(): static
    {
        return $this->state(fn () => ['push_token' => null]);
    }
}
