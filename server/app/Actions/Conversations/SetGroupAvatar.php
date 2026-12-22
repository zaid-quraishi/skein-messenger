<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Actions\Users\UploadAvatar;
use App\Actions\Watermarks\Participants;
use App\Events\ConversationChanged;
use App\Exceptions\ApiException;
use App\Support\SystemEvent;

/**
 * Set or clear a group's avatar. Admin always; any member while the group's
 * `members_can_edit_info` permission is open.
 *
 * The reference is stored in the same shape a user profile avatar uses, so a client renders a
 * group avatar and a user avatar by one path.
 */
final class SetGroupAvatar
{
    /**
     * The reference ceiling.
     *
     * `conversations.avatar_url` is `text`, so unlike the title's `varchar(120)` there is no
     * column backstop and this constant is the only bound. It is generous enough for a signed
     * CDN URL with a query string and small enough that five hundred conversation rows in one
     * delta stay a sane payload.
     */
    public const MAX_LENGTH = 2048;

    public function __construct(private readonly MembershipTransaction $transaction) {}

    public function handle(int $conversationId, int $actorId, mixed $avatarUrl): void
    {
        $avatarUrl = self::validate($avatarUrl);

        $this->transaction->run(function (MembershipTransaction $tx) use ($conversationId, $actorId, $avatarUrl) {
            $tx->event(
                $conversationId,
                SystemEvent::AVATAR_CHANGED,
                $actorId,
                write: fn () => $tx->confirmEditInfo($conversationId, $actorId),
                event: fn () => SystemEvent::avatarChanged($actorId),
                requiresEditInfo: true,
                set: ['avatar_url' => $avatarUrl],
            );

            ConversationChanged::dispatch($conversationId, Participants::of($conversationId));
        });
    }

    /**
     * A reference this server minted, or null to clear. Anything else is permanently invalid.
     *
     * Minted means exactly what `UploadAvatar::url()` returns: `config('app.url')` followed by
     * `GET /avatars/{key}` with a key matching the upload's own key pattern.
     *
     * @throws ApiException 422 validation_failed
     */
    public static function validate(mixed $avatarUrl): ?string
    {
        if ($avatarUrl === null || $avatarUrl === '') {
            return null;
        }

        if (! is_string($avatarUrl)) {
            throw ApiException::validation(['avatar_url' => ['invalid']]);
        }

        if (strlen($avatarUrl) > self::MAX_LENGTH) {
            throw ApiException::validation(['avatar_url' => ['too_long']]);
        }

        if (! self::isMinted($avatarUrl)) {
            throw ApiException::validation(['avatar_url' => ['invalid']]);
        }

        return $avatarUrl;
    }

    /** Whether a stored reference is one of this server's own avatar URLs. */
    public static function isMinted(string $avatarUrl): bool
    {
        // A well-formed placeholder key, cut off again: the route's own prefix, built the way
        // every stored reference was built.
        $sample = '00/00000000-0000-0000-0000-000000000000';
        $prefix = substr(UploadAvatar::url($sample), 0, -strlen($sample));

        return preg_match('#\A'.preg_quote($prefix, '#').UploadAvatar::KEY_PATTERN.'\z#', $avatarUrl) === 1;
    }
}
