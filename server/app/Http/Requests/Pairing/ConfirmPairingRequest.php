<?php

declare(strict_types=1);

namespace App\Http\Requests\Pairing;

use Illuminate\Foundation\Http\FormRequest;

/** `POST /devices/link`. One field, and NOT the one a reader expects to find beside it. */
class ConfirmPairingRequest extends FormRequest
{
    /** @return array<string, mixed> */
    public function rules(): array
    {
        return [
            'code' => ['required', 'string', 'max:64'],
        ];
    }

    public function code(): string
    {
        return (string) $this->validated('code');
    }
}
