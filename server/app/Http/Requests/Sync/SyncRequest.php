<?php

declare(strict_types=1);

namespace App\Http\Requests\Sync;

use App\Data\SyncRequestData;
use Illuminate\Foundation\Http\FormRequest;

/**
 * Sync is a POST because the cursor list is unbounded and does not fit a URL. It is a read
 * expressed as a request body; a GET with a query string breaks at a few dozen conversations.
 */
class SyncRequest extends FormRequest
{
    /** @return array<string, mixed> */
    public function rules(): array
    {
        return [
            'd.cursors' => ['nullable', 'array', 'max:'.(int) config('skein.sync.max_cursors')],
            'd.cursors.*.cid' => ['required'],
            'd.cursors.*.since_rev' => ['nullable', 'integer', 'min:0'],
            'd.limit' => ['nullable', 'integer'],
        ];
    }

    public function toData(): SyncRequestData
    {
        $cursors = [];

        foreach ((array) $this->input('d.cursors', []) as $cursor) {
            $cid = $cursor['cid'] ?? null;

            if (! is_int($cid) && ! (is_string($cid) && ctype_digit($cid))) {
                continue;
            }

            $cursors[(int) $cid] = max(0, (int) ($cursor['since_rev'] ?? 0));
        }

        $limit = (int) $this->input('d.limit', config('skein.sync.limit_default'));

        return new SyncRequestData(
            cursors: $cursors,
            limit: max(1, min($limit, (int) config('skein.sync.limit_max'))),
        );
    }
}
