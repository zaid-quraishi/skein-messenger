<?php

declare(strict_types=1);

namespace App\Http\Requests\Auth;

use App\Support\DisplayNames;
use App\Support\Usernames;
use Closure;
use Illuminate\Foundation\Http\FormRequest;

/**
 * Both fields are validated here, before the action writes anything, so a request failing on
 * one field leaves the account entirely unchanged.
 *
 * The reserved-name check deliberately does NOT live here: it answers `422 username_reserved`,
 * a distinct code from `422 validation_failed`, and a validation rule can only produce the
 * latter.
 */
class CompleteProfileRequest extends FormRequest
{
    protected function prepareForValidation(): void
    {
        $this->merge(['display_name' => DisplayNames::normalise($this->input('display_name'))]);
    }

    /** @return array<string, mixed> */
    public function rules(): array
    {
        return [
            'username' => [
                'required', 'string',
                function (string $attribute, mixed $value, Closure $fail): void {
                    if (! is_string($value) || ! Usernames::hasValidShape($value)) {
                        $fail('format');
                    }
                },
            ],
            'display_name' => [
                'required', 'string',
                function (string $attribute, mixed $value, Closure $fail): void {
                    if (! is_string($value) || ! DisplayNames::isValid($value)) {
                        $fail('format');
                    }
                },
            ],
        ];
    }
}
