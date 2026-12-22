<?php

declare(strict_types=1);

namespace App\Models;

use Database\Factories\AuthCodeFactory;
use Illuminate\Database\Eloquent\Factories\HasFactory;
use Illuminate\Database\Eloquent\Model;

/**
 * @property string $email
 * @property string|null $code_hash
 * @property int $attempts_left
 */
class AuthCode extends Model
{
    /** @use HasFactory<AuthCodeFactory> */
    use HasFactory;

    public $incrementing = false;

    public const UPDATED_AT = 'updated_at';

    public const CREATED_AT = null;

    protected $primaryKey = 'email';

    protected $keyType = 'string';

    protected $fillable = [
        'email',
        'code_hash',
        'expires_at',
        'attempts_left',
        'locked_until',
        'issued_at',
    ];

    /**
     * The hash is a verifier for a bearer secret. It never leaves the row.
     *
     * @var list<string>
     */
    protected $hidden = ['code_hash'];

    protected function casts(): array
    {
        return [
            'expires_at' => 'immutable_datetime',
            'locked_until' => 'immutable_datetime',
            'issued_at' => 'immutable_datetime',
            'consumed_at' => 'immutable_datetime',
            'updated_at' => 'immutable_datetime',
            'attempts_left' => 'integer',
        ];
    }
}
