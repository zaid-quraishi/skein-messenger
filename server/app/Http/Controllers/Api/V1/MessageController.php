<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Messaging\ClosePoll;
use App\Actions\Messaging\DeleteMessage;
use App\Actions\Messaging\EditMessage;
use App\Actions\Messaging\MessageReceipts;
use App\Actions\Messaging\PinMessage;
use App\Actions\Messaging\ReactMessage;
use App\Actions\Messaging\SendMessage;
use App\Actions\Messaging\VotePoll;
use App\Actions\Scheduling\ScheduleMessage;
use App\Data\SendMessageData;
use App\Exceptions\ApiException;
use App\Http\Controllers\Controller;
use App\Http\Requests\Messages\SendMessageRequest;
use App\Support\Envelope;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;

class MessageController extends Controller
{
    /**
     * POST /conversations/{id}/messages
     *
     * `201` on create and `200` on a dedupe hit, with a BYTE-IDENTICAL body in both cases -- so
     * a client that ignores the status is still correct and the status is a free metrics
     * signal. On a dedupe hit the `cid` is the original message's conversation, which may
     * differ from the path.
     */
    public function store(
        SendMessageRequest $request,
        string $id,
        SendMessage $send,
        ScheduleMessage $schedule,
    ): JsonResponse {
        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        Envelope::assertCid($id, $request->input('cid'));

        if (($scheduledAt = $request->scheduledAt()) !== null) {
            $parked = $schedule->handle(
                userId: (int) $request->user()?->id,
                senderDeviceId: $request->user()?->currentAccessToken()?->device_id,
                conversationId: $id,
                clientId: $request->clientId(),
                type: $request->input('d.type', $request->input('type')),
                body: $request->input('d.body', $request->input('body')),
                attachmentId: $request->input('d.attachment_id', $request->input('attachment_id')),
                parentMessageId: $request->input('d.parent_message_id', $request->input('parent_message_id')),
                scheduledAt: $scheduledAt,
            );

            // Not an `Envelope`: a park is not a `msg.ack`, it carries no `message_id`, no
            // `seq` and no `rev`, and 202 is literally "accepted for processing later". See
            // `ScheduleMessage`.
            return response()->json($parked['d'], $parked['parked'] ? 202 : 200);
        }

        $result = $send->handle(new SendMessageData(
            conversationId: (int) $id,
            senderId: (int) $request->user()?->id,
            senderDeviceId: $request->user()?->currentAccessToken()?->device_id,
            clientId: $request->clientId(),
            type: $request->input('d.type', $request->input('type')),
            body: $request->input('d.body', $request->input('body')),
            attachmentId: $request->input('d.attachment_id', $request->input('attachment_id')),
            // The same rule, for the same reason, one field later: the parent probe runs after
            // the dedupe probe, so a retry of an accepted reply resolves without re-validating
            // anything.
            parentMessageId: $request->input('d.parent_message_id', $request->input('parent_message_id')),
            poll: $request->input('d.poll', $request->input('poll')),
            contact: $request->input('d.contact', $request->input('contact')),
            location: $request->input('d.location', $request->input('location')),
            sticker: $request->input('d.sticker', $request->input('sticker')),
            albumId: $request->albumId(),
        ));

        return response()->json(
            Envelope::server('msg.ack', $result['cid'], $result['d']),
            $result['deduped'] ? 200 : 201,
        );
    }

    /**
     * PATCH /messages/{id} -- one indistinguishable 404 for "not yours", "already deleted",
     * "system message", "past the window" and "does not exist".
     */
    public function update(Request $request, string $id, EditMessage $edit): JsonResponse
    {
        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        $result = $edit->handle(
            (int) $id,
            (int) $request->user()?->id,
            $request->input('d.body', $request->input('body')),
            // Accepted so it can be refused when it names anything other than the attachment
            // already bound: the reference is immutable for the life of the message.
            $request->input('d.attachment_id', $request->input('attachment_id')),
        );

        return response()->json(Envelope::server('msg.edit', $result['cid'], $result['d']));
    }

    /**
     * DELETE /messages/{id} -- idempotent, returning the original `deleted_at` and `rev` on a
     * repeat.
     */
    public function destroy(Request $request, string $id, DeleteMessage $delete): JsonResponse
    {
        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        $result = $delete->handle((int) $id, (int) $request->user()?->id);

        return response()->json(Envelope::server('msg.delete', $result['cid'], $result['d']));
    }

    /**
     * GET /messages/{id}/receipts -- who received and who read one of your own messages.
     *
     * A plain read, so a bare GET and a bare JSON body rather than an `Envelope` -- like
     * `/conversations`, `/users`, `/search` and `/config`. It is the only route in the product
     * that carries per-recipient receipt detail, and it carries no state: see
     * `MessageReceipts`, which is one SELECT over the participant watermarks and this message's
     * `seq`.
     */
    public function receipts(Request $request, string $id, MessageReceipts $receipts): JsonResponse
    {
        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        return response()->json([
            'recipients' => $receipts->handle((int) $id, (int) $request->user()?->id),
        ]);
    }

    /**
     * PUT /messages/{id}/reaction -- set, idempotent.
     *
     * `200` with `{message_id, rev, reactions}`, and the same body whether the operation
     * changed anything or was the replay of one that already landed: a no-op short-circuits
     * inside the action without allocating a `rev`, and returns the message's existing one
     * alongside the same list.
     */
    public function react(Request $request, string $id, ReactMessage $react): JsonResponse
    {
        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        $result = $react->set(
            (int) $id,
            (int) $request->user()?->id,
            $request->input('d.emoji', $request->input('emoji')),
        );

        return response()->json(Envelope::server('msg.react', $result['cid'], $result['d']));
    }

    /**
     * PUT /messages/{id}/vote -- the voter's whole option set.
     *
     * The body carries `options`, a list of indices, and an empty list is a RETRACTION rather
     * than a malformed request: "I hold no options" is a state the voter can legitimately ask
     * for, and expressing it as the same verb with an empty set is what keeps the operation
     * idempotent. There is no separate un-vote route for the same reason there is no separate
     * un-set.
     */
    public function vote(Request $request, string $id, VotePoll $vote): JsonResponse
    {
        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        $options = $request->input('d.options', $request->input('options'));

        if (! is_array($options)) {
            throw ApiException::validation(['options' => ['required']]);
        }

        $result = $vote->handle((int) $id, (int) $request->user()?->id, array_values($options));

        return response()->json(Envelope::server('poll.update', null, $result));
    }

    /**
     * POST /messages/{id}/poll/close -- author-only, one-way, idempotent.
     *
     * POST and not DELETE: closing is not the removal of anything, and not PUT because there
     * is no body and no state to submit — the operation is its own whole description.
     */
    public function closePoll(Request $request, string $id, ClosePoll $close): JsonResponse
    {
        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        $result = $close->handle((int) $id, (int) $request->user()?->id);

        return response()->json(Envelope::server('poll.update', null, $result));
    }

    /**
     * PUT /messages/{id}/pin — set; DELETE — clear. The reaction pair's shape: no body on
     * either, the verb is the operation, and both answer the same three keys.
     */
    public function pin(Request $request, string $id, PinMessage $pins): JsonResponse
    {
        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        return response()->json(
            Envelope::server('pin.update', null, $pins->set((int) $id, (int) $request->user()?->id)),
        );
    }

    public function unpin(Request $request, string $id, PinMessage $pins): JsonResponse
    {
        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        return response()->json(
            Envelope::server('pin.update', null, $pins->clear((int) $id, (int) $request->user()?->id)),
        );
    }

    /**
     * DELETE /messages/{id}/reaction -- clear, idempotent.
     *
     * The same body as `react()`, with `reactions` carrying whatever the other participants
     * still hold -- an empty list is a state the caller must be able to render, so the key is
     * present unconditionally here even though a message row omits it when empty.
     *
     * It reads no request body at all. That is what makes "clear" unreachable from a malformed
     * set and vice versa: the verb is the whole operation.
     */
    public function clearReaction(Request $request, string $id, ReactMessage $react): JsonResponse
    {
        if (! ctype_digit($id)) {
            throw ApiException::notFound();
        }

        $result = $react->clear((int) $id, (int) $request->user()?->id);

        return response()->json(Envelope::server('msg.react', $result['cid'], $result['d']));
    }
}
