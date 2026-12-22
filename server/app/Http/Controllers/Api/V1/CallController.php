<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Calls\PlaceCall;
use App\Actions\Calls\TransitionCall;
use App\Http\Controllers\Controller;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;

/**
 * The six call verbs. Actions are REST so the database serialises them; events ride the socket.
 * Every transition that finds the call already elsewhere answers 409 carrying the row's current
 * state — the client renders the truth instead of a stuck screen.
 */
class CallController extends Controller
{
    public function __construct(
        private readonly PlaceCall $place,
        private readonly TransitionCall $transition,
    ) {}

    public function place(Request $request): JsonResponse
    {
        $validated = $request->validate([
            'conversation_id' => ['required', 'integer'],
            'sdp' => ['required', 'string', 'max:65536'],
            'kind' => ['nullable', 'in:voice,video'],
        ]);

        $result = $this->place->handle(
            (int) $validated['conversation_id'],
            (int) $request->user()->id,
            $request->user()?->currentAccessToken()?->device_id === null
                ? null
                : (int) $request->user()->currentAccessToken()->device_id,
            $validated['sdp'],
            $validated['kind'] ?? 'voice',
        );

        if ($result === null) {
            return response()->json(['error' => ['code' => 'not_found']], 404);
        }

        $row = $result['call'];

        return response()->json([
            'call_id' => $row->id === null ? null : (int) $row->id,
            'state' => (string) $row->state,
            'reason' => $row->reason === null ? null : (string) $row->reason,
        ], $result['busy'] ? 200 : 201);
    }

    public function answer(Request $request, string $id): JsonResponse
    {
        $validated = $request->validate(['sdp' => ['required', 'string', 'max:65536']]);
        $userId = (int) $request->user()->id;

        $row = $this->transition->to((int) $id, ['ringing'], 'active', null, 'callee', $userId);
        if ($row === null) {
            return $this->conflict((int) $id, (int) $request->user()->id);
        }

        $this->transition->fan('call.answer', $row, [
            'sdp' => $validated['sdp'],
            'answered_by' => (string) $userId,
        ]);

        return response()->json(['call_id' => (int) $row->id, 'state' => 'active']);
    }

    public function decline(Request $request, string $id): JsonResponse
    {
        $row = $this->transition->to((int) $id, ['ringing'], 'ended', 'declined', 'callee', (int) $request->user()->id);
        if ($row === null) {
            return $this->conflict((int) $id, (int) $request->user()->id);
        }
        $this->transition->fan('call.end', $row, ['reason' => 'declined']);

        return response()->json(['call_id' => (int) $row->id, 'state' => 'ended', 'reason' => 'declined']);
    }

    /**
     * One endpoint for cancel, hang-up and media-failure: a ringing call ended by its caller is
     * `cancelled`; an active call ends `completed` unless the body says `failed`. A callee
     * "ending" a ringing call is a decline and is routed to that verb's semantics client-side.
     */
    public function end(Request $request, string $id): JsonResponse
    {
        $validated = $request->validate(['reason' => ['nullable', 'in:failed']]);
        $userId = (int) $request->user()->id;

        $asCancel = $this->transition->to((int) $id, ['ringing'], 'ended', 'cancelled', 'caller', $userId);
        if ($asCancel !== null) {
            $this->transition->fan('call.end', $asCancel, ['reason' => 'cancelled']);

            return response()->json(['call_id' => (int) $asCancel->id, 'state' => 'ended', 'reason' => 'cancelled']);
        }

        $reason = ($validated['reason'] ?? null) === 'failed' ? 'failed' : 'completed';
        $row = $this->transition->to((int) $id, ['active'], 'ended', $reason, 'either', $userId);
        if ($row === null) {
            return $this->conflict((int) $id, (int) $request->user()->id);
        }
        $this->transition->fan('call.end', $row, ['reason' => $reason]);

        return response()->json(['call_id' => (int) $row->id, 'state' => 'ended', 'reason' => $reason]);
    }

    public function ice(Request $request, string $id): JsonResponse
    {
        $validated = $request->validate(['candidate' => ['required', 'string', 'max:4096']]);
        $userId = (int) $request->user()->id;

        $call = $this->transition->current((int) $id);
        if ($call === null
            || ((int) $call->caller_user_id !== $userId && (int) $call->callee_user_id !== $userId)) {
            return response()->json(['error' => ['code' => 'not_found']], 404);
        }
        if ((string) $call->state === 'ended') {
            return $this->conflict((int) $id, (int) $request->user()->id);
        }

        $this->transition->fan('call.ice', $call, [
            'candidate' => $validated['candidate'],
            'from' => (string) $userId,
        ]);

        return response()->json(['relayed' => true]);
    }

    /**
     * coturn `use-auth-secret` minting: username is `expiry:user`, the credential is its HMAC
     * under the shared secret, TTL one hour, and the secret itself never leaves the
     * environment.
     */
    public function turnCredentials(Request $request): JsonResponse
    {
        $secret = (string) config('skein.turn_secret');
        $host = (string) config('skein.turn_host');
        if ($secret === '' || $host === '') {
            return response()->json(['error' => ['code' => 'turn_unconfigured']], 503);
        }

        $username = (time() + 3600).':'.(int) $request->user()->id;
        $credential = base64_encode(hash_hmac('sha1', $username, $secret, true));

        return response()->json([
            'username' => $username,
            'credential' => $credential,
            'ttl' => 3600,
            'uris' => [
                'stun:'.$host.':3478',
                'turn:'.$host.':3478?transport=udp',
                'turn:'.$host.':3478?transport=tcp',
            ],
        ]);
    }

    private function conflict(int $callId, int $userId): JsonResponse
    {
        $current = $this->transition->current($callId);

        if ($current !== null
            && (int) $current->caller_user_id !== $userId
            && (int) $current->callee_user_id !== $userId) {
            $current = null;
        }

        // The house envelope carries the collapse data in `fields` (the client's ErrorEnvelope
        // decodes only `error`); the top-level copies are for humans.
        return response()->json([
            'error' => [
                'code' => 'call_state',
                'fields' => [
                    'state' => $current?->state === null ? [] : [(string) $current->state],
                    'reason' => $current?->reason === null ? [] : [(string) $current->reason],
                ],
            ],
            'state' => $current?->state,
            'reason' => $current?->reason,
        ], $current === null ? 404 : 409);
    }
}
