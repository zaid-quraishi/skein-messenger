<?php

declare(strict_types=1);

namespace App\Http\Requests\Pairing;

use Illuminate\Foundation\Http\FormRequest;

/**
 * `POST /link`. The only thing a client with no credential may say about itself: what it
 * proposes to be called.
 *
 * The bound is `VerifyAuthRequest`'s `device.name` bound, character for character -- 64,
 * nullable, and an over-length name is a 422 here rather than a silent truncation later. It
 * has to be: `devices.name` is one column with one width, and a creation path that admitted
 * more than the other would turn a 422 into a 500 at INSERT.
 */
class OpenPairingRequest extends FormRequest
{
    /** @return array<string, mixed> */
    public function rules(): array
    {
        return [
            'device_name' => ['nullable', 'string', 'max:64'],
        ];
    }

    public function deviceName(): ?string
    {
        $name = $this->validated('device_name');

        return is_string($name) ? $name : null;
    }
}
