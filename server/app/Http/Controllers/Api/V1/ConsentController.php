<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Http\Controllers\Controller;
use App\Support\Present;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;

final class ConsentController extends Controller
{
    public function store(Request $request): JsonResponse
    {
        $user = $request->user();

        $posted = $request->input('version');
        $version = is_numeric($posted) ? (int) $posted : 1;

        // `notice`: the only current client that posts here is the policy-change notice.
        $device = $user->currentAccessToken()?->device_id;
        $user->recordConsent($version, 'notice', $device === null ? null : (int) $device);

        /*
         * `Present::stamp`, not `toJSON()`. Every timestamp this API serves goes out through
         * that helper, which is `toIso8601ZuluString('millisecond')` -- and the migration that
         * added this column argues at length that it is `timestamptz(3)` precisely so it sits
         * on the same grid as the rest. Serialising it with `toJSON()` would put microseconds
         * and a numeric offset on the one value in the system whose job is to be EVIDENCE,
         * which is the mistake the column type was chosen to avoid, made one layer up. It was
         * written that way first; `ConsentTest`'s wire-format case is the fence, and it was
         * falsified by putting `toJSON()` back and watching it fail.
         */
        return response()->json([
            'consent_version' => $user->consent_version,
            'consented_at' => Present::stamp($user->consented_at),
        ]);
    }
}
