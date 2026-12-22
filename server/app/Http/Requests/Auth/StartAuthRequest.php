<?php

declare(strict_types=1);

namespace App\Http\Requests\Auth;

use App\Support\Normalise;
use Illuminate\Foundation\Http\FormRequest;

/**
 * Validation runs against the *normalised* address, so `" Person@Example.com "` and
 * `person@example.com` are one input by the time any rule sees them.
 */
class StartAuthRequest extends FormRequest
{
    protected function prepareForValidation(): void
    {
        $this->merge(['email' => Normalise::email($this->input('email'))]);
    }

    /** @return array<string, mixed> */
    public function rules(): array
    {
        return [
            'email' => ['required', 'string', 'max:254', 'email:rfc'],
        ];
    }

    public function normalisedEmail(): string
    {
        return (string) $this->validated('email');
    }
}
