<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Safety\FileReport;
use App\Http\Controllers\Controller;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;

/**
 * `POST /reports` -- one route, one table.
 *
 * Not to be confused with its neighbour `POST /problem-reports`, which is the in-app "report a
 * problem" DEBUG upload: a ring buffer of client_ids and error codes about the software. This
 * one is about a PERSON. They share a `report_id` response key deliberately -- the two clients
 * parse one shape -- and nothing else.
 *
 * This validator says what a well-formed request looks like: which keys, of which types.
 */
final class ReportController extends Controller
{
    /**
     * 201 `{report_id}` -- the id the client shows and a support conversation quotes.
     * `ProblemReportController`'s status and key, so the two report gestures answer in one
     * shape.
     */
    public function store(Request $request, FileReport $action): JsonResponse
    {
        $validated = $request->validate([
            'reported_user_id' => ['required', 'integer', 'min:1'],
            'conversation_id' => ['nullable', 'integer', 'min:1', 'required_with:message_id'],
            'message_id' => ['nullable', 'integer', 'min:1'],
            'reason' => ['required', 'string'],
            'note' => ['nullable', 'string'],
        ]);

        $id = $action->handle(
            reporterId: (int) $request->user()?->id,
            reportedUserId: (int) $validated['reported_user_id'],
            reason: (string) $validated['reason'],
            conversationId: isset($validated['conversation_id']) ? (int) $validated['conversation_id'] : null,
            messageId: isset($validated['message_id']) ? (int) $validated['message_id'] : null,
            note: $validated['note'] ?? null,
        );

        return response()->json(['report_id' => $id], 201);
    }
}
