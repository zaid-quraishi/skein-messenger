<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Scheduling\CancelScheduledMessage;
use App\Actions\Scheduling\ListScheduledMessages;
use App\Http\Controllers\Controller;
use App\Support\ConversationGate;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;

/**
 * The two cold routes of the scheduling lifecycle.
 *
 * ```
 * GET    /conversations/{id}/scheduled                 -> 200 {scheduled: [...]}
 * DELETE /conversations/{id}/scheduled/{clientId}      -> 204
 *
 * ```
 */
class ScheduledMessageController extends Controller
{
    public function __construct(private readonly ConversationGate $gate) {}

    public function index(Request $request, string $id, ListScheduledMessages $action): JsonResponse
    {
        $me = (int) $request->user()?->id;
        $conversation = $this->gate->participation($me, $id);

        return response()->json(['scheduled' => $action->handle($me, (int) $conversation->id)]);
    }

    public function destroy(
        Request $request,
        string $id,
        string $clientId,
        CancelScheduledMessage $action,
    ): Response {
        $me = (int) $request->user()?->id;
        $conversation = $this->gate->participation($me, $id);

        if (preg_match('/^[0-9a-fA-F-]{36}$/', $clientId) === 1) {
            $action->handle($me, (int) $conversation->id, $clientId);
        }

        return response()->noContent();
    }
}
