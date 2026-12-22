<?php

declare(strict_types=1);

namespace Database\Factories;

use App\Support\Normalise;
use Illuminate\Contracts\Database\Query\Expression;
use Illuminate\Database\Eloquent\Factories\Factory;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

class AuthCodeFactory extends Factory
{
    public function definition(): array
    {
        return [
            'email' => Normalise::email(fake()->unique()->safeEmail()),
            'code_hash' => self::sha256Shaped(),
            'expires_at' => now()->addMinutes(10),
            'attempts_left' => 5,
            'locked_until' => null,
            'issued_at' => now(),
            'consumed_at' => null,
        ];
    }

    public function expired(): static
    {
        return $this->state(fn () => ['expires_at' => now()->subMinute()]);
    }

    public function consumed(): static
    {
        return $this->state(fn () => [
            'consumed_at' => now(),
            'code_hash' => null,
        ]);
    }

    /**
     * The fifth failed attempt arms the lockout and nulls the hash in one statement, so a
     * locked row never still carries a guessable verifier.
     */
    public function lockedOut(): static
    {
        return $this->state(fn () => [
            'attempts_left' => 0,
            'locked_until' => now()->addMinutes(15),
            'code_hash' => null,
        ]);
    }

    public function forEmail(string $email): static
    {
        return $this->state(fn () => ['email' => Normalise::email($email)]);
    }

    public function withRandomToken(): static
    {
        return $this->state(fn () => ['code_hash' => self::sha256Shaped()]);
    }

    private static function sha256Shaped(): Expression
    {
        return DB::raw("decode('".hash('sha256', (string) Str::uuid())."', 'hex')");
    }
}
