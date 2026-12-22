<?php

declare(strict_types=1);

namespace App\Http\Requests\Messages;

use Carbon\CarbonImmutable;
use Illuminate\Contracts\Validation\Validator;
use Illuminate\Foundation\Http\FormRequest;

/**
 * Validates `client_id`'s presence and UUID shape, and -- when it is present -- `scheduled_at`.
 *
 * Body and type validation deliberately do NOT happen here.
 */
class SendMessageRequest extends FormRequest
{
    protected function prepareForValidation(): void
    {
        // The envelope carries the client identifier as `id`; accept the flat form too so the
        // field has one name by the time anything reads it.
        if (! $this->has('client_id') && $this->has('id')) {
            $this->merge(['client_id' => $this->input('id')]);
        }

        // The same treatment, for the same reason, one field later: `scheduled_at` rides
        // inside `d` beside `type` and `body`, and a rule cannot be written against two
        // spellings of one field without being written twice.
        if (! $this->has('scheduled_at') && $this->has('d.scheduled_at')) {
            $this->merge(['scheduled_at' => $this->input('d.scheduled_at')]);
        }

        // And for `album_id`, which a client may put beside `client_id` at the top level or
        // inside `d` beside `type` and `attachment_id`.
        if (! $this->has('album_id') && $this->has('d.album_id')) {
            $this->merge(['album_id' => $this->input('d.album_id')]);
        }
    }

    /** @return array<string, mixed> */
    public function rules(): array
    {
        return [
            'client_id' => ['required', 'uuid'],
            'scheduled_at' => ['sometimes', 'nullable', 'date'],
            'album_id' => ['sometimes', 'nullable', 'uuid'],
        ];
    }

    /**
     * The three bounds, after the shape rule has passed. They live here rather than in
     * `rules()` because two of the three are relative to `now()` and the third names a
     * *different* field in its refusal.
     *
     * @return array<int, callable>
     */
    public function after(): array
    {
        return [function (Validator $validator): void {
            $value = $this->scheduledAt();

            // Absent, null, or already refused as unparseable: nothing to bound.
            if ($value === null || $validator->errors()->has('scheduled_at')) {
                return;
            }

            $at = CarbonImmutable::parse($value);
            $now = CarbonImmutable::now();

            if ($at->lessThan($now->addSeconds((int) config('skein.scheduling.min_lead_seconds')))) {
                $validator->errors()->add('scheduled_at', 'too_soon');
            } elseif ($at->greaterThan($now->addDays((int) config('skein.scheduling.max_horizon_days')))) {
                $validator->errors()->add('scheduled_at', 'too_far');
            }

            $type = $this->input('d.type', $this->input('type'));

            if ($type !== null && $type !== '' && $type !== 'text') {
                $validator->errors()->add('type', 'unsupported');
            }
        }];
    }

    public function clientId(): string
    {
        return (string) $this->validated('client_id');
    }

    /** The validated album id, or null when the send is not part of an album. */
    public function albumId(): ?string
    {
        $value = $this->validated('album_id');

        return $value === null ? null : (string) $value;
    }

    /**
     * The raw instant the caller named, or null when this is an ordinary send.
     *
     * Null and absent collapse to one answer on purpose: `MessageController` has exactly one
     * `if` to write, and `SkeinJson`'s `explicitNulls = false` means a client that models the
     * field as nullable omits it anyway.
     */
    public function scheduledAt(): ?string
    {
        $value = $this->input('scheduled_at');

        return $value === null || $value === '' ? null : (string) $value;
    }
}
