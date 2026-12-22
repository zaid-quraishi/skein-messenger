<?php

declare(strict_types=1);

namespace App\Models;

use Illuminate\Database\Eloquent\Model;

/**
 * The audit trail. No record ever carries a plaintext code or a bearer credential -- `outcome`
 * is a closed vocabulary and `user_agent` is the only free text.
 *
 * @property string $email
 * @property string|null $ip
 * @property string $outcome
 */
class AuthEvent extends Model
{
    public const UPDATED_AT = null;

    protected $fillable = [
        'email',
        'ip',
        'outcome',
        'user_agent',
    ];

    protected function casts(): array
    {
        return [
            'created_at' => 'immutable_datetime',
        ];
    }
}
