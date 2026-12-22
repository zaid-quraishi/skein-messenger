<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Folders\CreateFolder;
use App\Actions\Folders\DeleteFolder;
use App\Actions\Folders\RenameFolder;
use App\Actions\Folders\ReorderFolders;
use App\Exceptions\ApiException;
use App\Http\Controllers\Controller;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;

/**
 * Folder maintenance -- four operations, four routes.
 *
 * ```
 * POST   /folders        {"name": "Work"}        -> 201 {id, name, position}
 * PATCH  /folders/{id}   {"name": "Work stuff"}  -> 200 {id, name, position}
 * PATCH  /folders        {"order": [3, 1, 7]}    -> 200 {folders: [...]}
 * DELETE /folders/{id}                           -> 204
 *
 * ```
 */
class FolderController extends Controller
{
    public function store(Request $request, CreateFolder $action): JsonResponse
    {
        // The bound and the character rules live in `DisplayNames`, inside the action, so
        // there is one name validator rather than a rule here and a rule there. This asserts
        // only that a string arrived.
        $request->validate(['name' => ['required', 'string']]);

        return response()->json(
            $action->handle((int) $request->user()?->id, $request->input('name')),
            201,
        );
    }

    public function update(Request $request, string $id, RenameFolder $action): JsonResponse
    {
        $request->validate(['name' => ['required', 'string']]);

        return response()->json($action->handle(
            (int) $request->user()?->id,
            $this->asId($id),
            $request->input('name'),
        ));
    }

    /**
     * The whole strip in one request rather than one request per drag, which is also why the
     * `folders` limiter can be as low as it is: a person rearranging ten folders issues one
     * request, not ten.
     */
    public function reorder(Request $request, ReorderFolders $action): JsonResponse
    {
        $validated = $request->validate([
            'order' => ['present', 'array'],
            'order.*' => ['integer', 'min:1'],
        ]);

        return response()->json([
            'folders' => $action->handle(
                (int) $request->user()?->id,
                array_values(array_map(intval(...), $validated['order'])),
            ),
        ]);
    }

    public function destroy(Request $request, string $id, DeleteFolder $action): Response
    {
        $action->handle((int) $request->user()?->id, $this->asId($id));

        return response()->noContent();
    }

    /**
     * A path segment that cannot name a folder is the same 404 a folder that is not the
     * caller's gets, decided before any statement runs -- passing it through to Postgres would
     * turn a client bug into `22P02` and a 500.
     */
    private function asId(string $id): int
    {
        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        return (int) $id;
    }
}
