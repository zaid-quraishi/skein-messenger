<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Devices\RegisterPushToken;
use App\Actions\Devices\RevokeDevice;
use App\Exceptions\ApiException;
use App\Http\Controllers\Controller;
use App\Models\Device;
use App\Models\User;
use App\Support\Present;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;

class DeviceController extends Controller
{
    /**
     * GET /devices -- the acting user's non-revoked devices only.
     *
     * No token and no push-token value appears anywhere in the payload; the presenter is an
     * allow-list, so a future column cannot leak into it.
     */
    public function index(Request $request): JsonResponse
    {
        $currentDeviceId = $request->user()?->currentAccessToken()?->device_id;

        $devices = Device::query()
            ->where('user_id', $request->user()?->id)
            ->whereNull('revoked_at')
            ->orderByDesc('last_seen_at')
            ->orderByDesc('created_at')
            ->get()
            ->map(fn (Device $d) => Present::device($d, current: (int) $d->id === (int) $currentDeviceId))
            ->all();

        return response()->json(['devices' => $devices]);
    }

    /**
     * DELETE /devices/{id} -- 204, idempotent, 404 for a device the user does not own.
     * Revoking the current device is permitted and kills the token that made the request.
     */
    public function destroy(Request $request, string $id, RevokeDevice $revoke): Response
    {
        $revoke->handle($this->ownedDevice($request, $id));

        return response()->noContent();
    }

    /**
     * PUT /devices/me/push-token -- acts only on the calling device, by construction: there is
     * no device id in the path to get wrong.
     */
    public function pushToken(Request $request, RegisterPushToken $register): Response
    {
        $validated = $request->validate([
            'push_token' => ['present', 'nullable', 'string', 'max:4096'],
        ]);

        $device = $request->user()?->currentAccessToken()?->device;

        if ($device === null) {
            throw ApiException::notFound();
        }

        $register->handle($device, $validated['push_token'] ?? null);

        return response()->noContent();
    }

    /**
     * POST /heartbeat -- the write itself is done by TouchDeviceLastSeen, so an
     * idle-but-connected client refreshes presence on the same interval as a busy one with no
     * second code path.
     */
    public function heartbeat(): Response
    {
        return response()->noContent();
    }

    private function ownedDevice(Request $request, string $id): Device
    {
        /** @var User|null $user */
        $user = $request->user();

        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        $device = Device::query()
            ->where('id', (int) $id)
            ->where('user_id', $user?->id)
            ->first();

        if ($device === null) {
            throw ApiException::notFound();
        }

        return $device;
    }
}
