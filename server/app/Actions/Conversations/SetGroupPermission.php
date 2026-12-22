<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Actions\Watermarks\Participants;
use App\Events\ConversationChanged;
use App\Exceptions\ApiException;
use App\Support\SystemEvent;

/**
 * Change one of a group's two permission settings. Admin only.
 *
 * One setting per call, by the same reasoning that kept title and avatar on separate routes:
 * two settings in one request forces "one system message or two" and "absent means what"
 * questions that a single-setting operation never asks.
 */
final class SetGroupPermission
{
    public const SETTINGS = ['members_can_send', 'members_can_edit_info'];

    public function __construct(private readonly MembershipTransaction $transaction) {}

    public function handle(int $conversationId, int $actorId, mixed $setting, mixed $value): void
    {
        if (! in_array($setting, self::SETTINGS, true)) {
            throw ApiException::validation(['setting' => ['invalid']]);
        }

        if (! is_bool($value)) {
            throw ApiException::validation(['value' => ['invalid']]);
        }

        $this->transaction->run(function (MembershipTransaction $tx) use ($conversationId, $actorId, $setting, $value) {
            $tx->event(
                $conversationId,
                SystemEvent::PERMISSIONS_CHANGED,
                $actorId,
                write: fn () => $tx->confirmAdmin($conversationId, $actorId),
                event: fn () => SystemEvent::permissionsChanged($actorId, $setting, $value),
                requiresAdmin: true,
                set: [$setting => $value ? 'true' : 'false'],
            );

            ConversationChanged::dispatch($conversationId, Participants::of($conversationId));
        });
    }
}
