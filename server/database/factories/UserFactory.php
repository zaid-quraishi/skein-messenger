<?php

declare(strict_types=1);

namespace Database\Factories;

use App\Models\User;
use Illuminate\Database\Eloquent\Factories\Factory;
use Illuminate\Support\Str;

/**
 * Skein has no passwords: authentication is an emailed six-digit code, so there is no
 * password, no remember_token and no email_verified_at.
 *
 * The default state is a complete profile. `provisional()` produces the pre-profile account
 * that /auth/verify creates -- username and display_name both null, which is the only
 * combination the users_profile_complete_together CHECK admits besides both set.
 *
 * @extends Factory<User>
 */
class UserFactory extends Factory
{
    public function definition(): array
    {
        $n = ++self::$sequence;

        return [
            // Stored already normalised: lowercase, trimmed.
            'email' => 'u'.$n.'.'.Str::lower(Str::random(8)).'@example.test',
            'username' => $this->username($n),
            'display_name' => fake()->name(),
        ];
    }

    /** An account created by /auth/verify that has not completed /auth/profile. */
    public function provisional(): static
    {
        return $this->state(fn () => [
            'username' => null,
            'display_name' => null,
        ]);
    }

    /** A per-process counter, NOT `fake()->unique()`. */
    private static int $sequence = 0;

    /**
     * Satisfies users_username_shape: 3-30 chars, starts with a letter, ends with a letter or
     * digit, no double underscore.
     */
    private function username(int $n): string
    {
        return 'u'.Str::lower(Str::random(8)).$n;
    }
}
