<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Auth\ManagePin;
use App\Actions\Users\SetReadReceipts;
use App\Http\Controllers\Controller;
use App\Models\User;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;

class PrivacyController extends Controller
{
    public function readReceipts(Request $request): JsonResponse
    {
        /** @var User $user */
        $user = $request->user();

        return response()->json(['enabled' => (bool) $user->read_receipts]);
    }

    public function setReadReceipts(Request $request, SetReadReceipts $action): JsonResponse
    {
        $request->validate(['enabled' => ['required', 'boolean']]);

        return response()->json([
            'enabled' => $action->handle(
                (int) $request->user()?->id,
                (bool) $request->boolean('enabled'),
            ),
        ]);
    }

    public function pin(Request $request, ManagePin $action): JsonResponse
    {
        return response()->json(['enabled' => $action->armed((int) $request->user()?->id)]);
    }

    public function setPin(Request $request, ManagePin $action): Response
    {
        $action->arm((int) $request->user()?->id, $request->input('pin'));

        return response()->noContent();
    }

    public function deletePin(Request $request, ManagePin $action): Response
    {
        $action->disarm((int) $request->user()?->id);

        return response()->noContent();
    }
}
