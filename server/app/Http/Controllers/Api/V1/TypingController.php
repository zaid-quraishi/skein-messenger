<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Watermarks\Participants;
use App\Events\TypingChanged;
use App\Http\Controllers\Controller;
use App\Support\ConversationGate;
use Illuminate\Http\Request;
use Illuminate\Http\Response;

/**
 * Typing is REST rather than a Pusher client event.
 *
 * Channels are per-user, and a client cannot publish to a channel it is not subscribed to, so
 * A could never reach B that way even if the socket were not receive-only. With client-side
 * debounce -- one call on start, refreshed every few seconds while typing -- the volume is
 * negligible at this scale.
 */
class TypingController extends Controller
{
    public function __construct(private readonly ConversationGate $gate) {}

    public function __invoke(Request $request): Response
    {
        $validated = $request->validate([
            'd.on' => ['nullable', 'boolean'],
            'on' => ['nullable', 'boolean'],
        ]);

        $userId = (int) $request->user()?->id;
        $conversation = $this->gate->participation($userId, $request->route('id'));

        $peers = array_values(array_filter(
            Participants::ofAcceptedConversation((int) $conversation->id),
            fn (int $id) => $id !== $userId,
        ));

        if ($peers !== []) {
            TypingChanged::dispatch(
                (int) $conversation->id,
                $peers,
                $userId,
                (bool) ($validated['d']['on'] ?? $validated['on'] ?? true),
            );
        }

        return response()->noContent();
    }
}
