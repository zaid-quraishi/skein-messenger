<?php

declare(strict_types=1);

namespace App\Models;

use Database\Factories\UserFactory;
use Illuminate\Database\Eloquent\Factories\HasFactory;
use Illuminate\Database\Eloquent\Model;
use Illuminate\Database\Eloquent\Relations\HasMany;
use Illuminate\Support\Facades\DB;
use Laravel\Sanctum\HasApiTokens;

/**
 * @property int $id
 * @property string $email
 * @property string|null $username
 * @property string|null $display_name
 */
class User extends Model
{
    /** @use HasFactory<UserFactory> */
    use HasApiTokens, HasFactory;

    protected $fillable = [
        'email',
        'username',
        'phone',
        'display_name',
        'avatar_url',
    ];

    protected function casts(): array
    {
        return [
            'created_at' => 'immutable_datetime',
            'updated_at' => 'immutable_datetime',
            'consented_at' => 'immutable_datetime',
        ];
    }

    /**
     * The identity a PRESENCE channel subscription signs in under. Laravel's default is
     * `getAuthIdentifier()`
     */
    public function getAuthIdentifierForBroadcasting(): string
    {
        $deviceId = $this->currentAccessToken()?->device_id;

        return $deviceId === null
            ? (string) $this->id
            : 'u'.$this->id.':d'.$deviceId;
    }

    /**
     * Does this account still owe agreement to the privacy policy?
     *
     * Keyed on the column here rather than derived at each call site, for
     * [hasCompleteProfile]'s reason exactly: a rule spread across its readers is a rule one of
     * them gets wrong. Its readers are `recordConsent()` and the conversation delta's
     * `policy_version`, and a third would be a third chance to write `!==` where `<` belongs.
     */
    public function owesConsent(): bool
    {
        return $this->consent_version === null
            || $this->consent_version < (int) config('skein.consent_version');
    }

    /**
     * Writes an agreement to `$version`, but only when it counts as one. Shared by every path
     * that can record consent -- `POST /me/consent`, which the policy-change notice posts, and
     * `POST /auth/verify`'s record at sign-in -- so the one rule for when a write counts lives
     * in one place rather than in two call sites that could drift apart.
     *
     * `$version` is whatever the caller actually showed: the posted value from the endpoint, or
     * the currently configured version from a sign-in screen that names no version of its own.
     * The write happens only when the account still owes agreement AND `$version` is at least
     * the CURRENTLY configured one.
     */
    public function recordConsent(int $version, string $source, ?int $deviceId): void
    {
        if (! $this->owesConsent() || $version < (int) config('skein.consent_version')) {
            return;
        }

        $at = now();

        DB::transaction(function () use ($version, $source, $deviceId, $at): void {
            $this->forceFill([
                'consented_at' => $at,
                'consent_version' => $version,
            ])->save();

            DB::table('consent_events')->insert([
                'user_id' => $this->id,
                'version' => $version,
                'source' => $source,
                'device_id' => $deviceId,
                'recorded_at' => $at,
            ]);
        });
    }

    /**
     * `username IS NULL` is the provisional-account marker, and the paired
     * users_profile_complete_together CHECK means it can never disagree with display_name.
     * Keyed on the column rather than a Sanctum ability so the same credential becomes
     * unrestricted the instant the profile completes.
     */
    public function hasCompleteProfile(): bool
    {
        return $this->username !== null;
    }

    /** @return HasMany<Device, $this> */
    public function devices(): HasMany
    {
        return $this->hasMany(Device::class);
    }

    /** @return HasMany<Participant, $this> */
    public function participants(): HasMany
    {
        return $this->hasMany(Participant::class);
    }
}
