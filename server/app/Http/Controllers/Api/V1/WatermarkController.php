<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Watermarks\AdvanceDelivered;
use App\Actions\Watermarks\AdvanceRead;
use App\Actions\Watermarks\MarkUnread;
use App\Http\Controllers\Controller;
use App\Models\Conversation;
use App\Support\ConversationGate;
use Illuminate\Http\Request;
use Illuminate\Http\Response;

/**
 * All three go through the same conversation-access gate, so a watermark request naming a
 * conversation the caller does not participate in fails exactly like one naming a conversation
 * that does not exist.
 */
class WatermarkController extends Controller
{
    public function __construct(private readonly ConversationGate $gate) {}

    public function read(Request $request, string $id, AdvanceRead $action): Response
    {
        [$conversation, $userId] = $this->resolve($request, $id);

        $action->handle((int) $conversation->id, $userId, $this->seq($request, 'seq'));

        return response()->noContent();
    }

    public function delivered(Request $request, string $id, AdvanceDelivered $action): Response
    {
        [$conversation, $userId] = $this->resolve($request, $id);

        $action->handle((int) $conversation->id, $userId, $this->seq($request, 'seq'));

        return response()->noContent();
    }

    public function unread(Request $request, string $id, MarkUnread $action): Response
    {
        [$conversation, $userId] = $this->resolve($request, $id);

        $action->handle((int) $conversation->id, $userId);

        return response()->noContent();
    }

    /** @return array{0: Conversation, 1: int} */
    private function resolve(Request $request, string $id): array
    {
        $userId = (int) $request->user()?->id;

        return [$this->gate->participation($userId, $id), $userId];
    }

    private function seq(Request $request, string $field): int
    {
        $validated = $request->validate([
            "d.{$field}" => ['nullable', 'integer', 'min:0'],
            $field => ['nullable', 'integer', 'min:0'],
        ]);

        return (int) ($validated['d'][$field] ?? $validated[$field] ?? 0);
    }
}
