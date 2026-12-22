<?php

declare(strict_types=1);

namespace App\Http\Requests\Auth;

use App\Support\Normalise;
use Illuminate\Foundation\Http\FormRequest;

class VerifyAuthRequest extends FormRequest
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
            'code' => ['required', 'string', 'regex:/^[0-9]{6}$/'],
            'pin' => ['nullable', 'string', 'max:16'],

            'device' => ['required', 'array'],
            'device.name' => ['nullable', 'string', 'max:64'],
            'device.platform' => ['required', 'string', 'in:android'],
            'device.push_token' => ['nullable', 'string', 'max:4096'],

            'policy_accepted' => ['sometimes', 'boolean'],
        ];
    }

    public function normalisedEmail(): string
    {
        return (string) $this->validated('email');
    }

    /** @return array{name: string|null, platform: string, push_token: string|null} */
    public function device(): array
    {
        return [
            'name' => $this->validated('device.name'),
            'platform' => (string) $this->validated('device.platform'),
            'push_token' => $this->validated('device.push_token'),
        ];
    }
}
