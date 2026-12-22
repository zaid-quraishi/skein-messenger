<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Sync\FetchMessageDelta;
use App\Http\Controllers\Controller;
use App\Http\Requests\Sync\SyncRequest;
use App\Support\Envelope;
use Illuminate\Http\JsonResponse;

class SyncController extends Controller
{
    /**
     * POST /sync -- the `sync.batch` envelope.
     *
     * Messages only. The conversation row, its participants, their profiles and every
     * watermark come from `GET /conversations?since=`; duplicating any of them here would
     * create a second source for a fact that already has one, and the two would eventually
     * disagree.
     */
    public function __invoke(SyncRequest $request, FetchMessageDelta $delta): JsonResponse
    {
        $payload = $delta->handle((int) $request->user()?->id, $request->toData());

        return response()->json(Envelope::server('sync.batch', null, $payload));
    }
}
