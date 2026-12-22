<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Exceptions\ApiException;
use App\Support\ErrorCode;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\DB;

final class ProblemReportController
{
    /**
     * The ring buffer is 500 lines on the device. A little headroom, then a hard stop -- this
     * endpoint is authenticated but a 50 MB upload is still a 50 MB upload.
     */
    private const MAX_ENTRIES = 600;

    /** Keys that would mean message content had reached the payload. */
    private const FORBIDDEN_KEYS = ['body', 'preview', 'text', 'message', 'content'];

    public function store(Request $request): JsonResponse
    {
        $validated = $request->validate([
            'entries' => ['required', 'array', 'max:'.self::MAX_ENTRIES],
            'entries.*' => ['array'],
            'note' => ['nullable', 'string', 'max:500'],
            'app_version' => ['nullable', 'string', 'max:32'],
            'platform' => ['nullable', 'string', 'max:16'],
            'os_version' => ['nullable', 'string', 'max:32'],
        ]);

        $this->rejectContent($validated['entries']);

        $user = $request->user();

        $id = DB::table('problem_reports')->insertGetId([
            'user_id' => $user?->id,
            'device_id' => $user?->currentAccessToken()?->device_id,
            'app_version' => $validated['app_version'] ?? null,
            'platform' => $validated['platform'] ?? null,
            'os_version' => $validated['os_version'] ?? null,
            'note' => $validated['note'] ?? null,
            'entries' => json_encode(array_values($validated['entries']), JSON_THROW_ON_ERROR),
            'entry_count' => count($validated['entries']),
            'created_at' => now(),
        ]);

        // The id is returned so a support conversation can quote it. It is not secret and it
        // identifies nothing about the content.
        return response()->json(['report_id' => $id], 201);
    }

    /** @param  array<int, array<string, mixed>>  $entries */
    private function rejectContent(array $entries): void
    {
        foreach ($entries as $index => $entry) {
            foreach (array_keys($entry) as $key) {
                if (in_array(mb_strtolower((string) $key), self::FORBIDDEN_KEYS, true)) {
                    throw new ApiException(
                        ErrorCode::ValidationFailed,
                        ["entries.{$index}" => ["A problem report may not carry message content ('{$key}')."]],
                    );
                }
            }
        }
    }
}
