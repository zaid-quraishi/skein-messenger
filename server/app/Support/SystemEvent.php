<?php

declare(strict_types=1);

namespace App\Support;

/**
 * The body of a server-authored conversation event.
 *
 * The stored body is compact JSON naming the kind and the user ids the event concerns; the
 * reading client renders and localises it.
 */
final class SystemEvent
{
    public const GROUP_CREATED = 'group_created';

    public const MEMBER_ADDED = 'member_added';

    public const MEMBER_REMOVED = 'member_removed';

    public const MEMBER_LEFT = 'member_left';

    public const MEMBER_PROMOTED = 'member_promoted';

    public const MEMBER_DEMOTED = 'member_demoted';

    public const TITLE_CHANGED = 'title_changed';

    public const AVATAR_CHANGED = 'avatar_changed';

    public const TIMER_CHANGED = 'timer_changed';

    public const MEMBER_JOINED = 'member_joined';

    public const DESCRIPTION_CHANGED = 'description_changed';

    public const PERMISSIONS_CHANGED = 'permissions_changed';

    /**
     * The permitted kinds, exactly. Not open-ended on the *server*: a body this class cannot
     * mint is a body no client will ever see. Open-endedness is a rule about how clients READ,
     * and it lives on the client.
     *
     * @var list<string>
     */
    public const KINDS = [
        self::GROUP_CREATED,
        self::MEMBER_ADDED,
        self::MEMBER_REMOVED,
        self::MEMBER_LEFT,
        self::MEMBER_PROMOTED,
        self::MEMBER_DEMOTED,
        self::TITLE_CHANGED,
        self::AVATAR_CHANGED,
        self::TIMER_CHANGED,
        self::MEMBER_JOINED,
        self::DESCRIPTION_CHANGED,
        self::PERMISSIONS_CHANGED,
    ];

    /** @param  list<int>  $targets */
    private function __construct(
        public readonly string $kind,
        public readonly ?int $actor,
        public readonly array $targets = [],
        public readonly ?string $role = null,
        public readonly ?string $value = null,
    ) {}

    public static function groupCreated(int $actor, string $title): self
    {
        return new self(self::GROUP_CREATED, $actor, value: $title);
    }

    public static function memberAdded(int $actor, int $target): self
    {
        return new self(self::MEMBER_ADDED, $actor, [$target]);
    }

    public static function memberRemoved(int $actor, int $target): self
    {
        return new self(self::MEMBER_REMOVED, $actor, [$target]);
    }

    /**
     * The leaver is the actor, not a target. There is no route by which one user makes another
     * leave, so a `member_left` naming someone other than its actor would describe an
     * operation that does not exist.
     */
    public static function memberLeft(int $actor): self
    {
        return new self(self::MEMBER_LEFT, $actor);
    }

    /**
     * A null actor is succession: the last admin left and the server promoted the
     * longest-standing remaining participant. Nobody performed it, so naming an actor would be
     * a lie, and the null is what stops the watermark advance in `CreateSystemMessage::insert`
     * from crediting anybody's read position for it.
     */
    public static function memberPromoted(?int $actor, int $target): self
    {
        return new self(self::MEMBER_PROMOTED, $actor, [$target], role: 'admin');
    }

    public static function memberDemoted(int $actor, int $target): self
    {
        return new self(self::MEMBER_DEMOTED, $actor, [$target], role: 'member');
    }

    public static function titleChanged(int $actor, string $title): self
    {
        return new self(self::TITLE_CHANGED, $actor, value: $title);
    }

    public static function avatarChanged(int $actor): self
    {
        return new self(self::AVATAR_CHANGED, $actor);
    }

    /**
     * The disappearing timer changed. `v` is the new duration in seconds as a string, and ''
     * for off -- a machine-readable value the READING client turns into words, exactly as
     * `title_changed` carries the raw title. Old builds render the neutral placeholder.
     */
    public static function timerChanged(int $actor, ?int $seconds): self
    {
        return new self(self::TIMER_CHANGED, $actor, value: $seconds === null ? '' : (string) $seconds);
    }

    /**
     * An arrival through the invite door. The joiner is the actor and there is no target,
     * because nobody added them: a `member_joined` naming an adder would describe an operation
     * that does not exist, exactly as `member_left` reasons at the other door.
     */
    public static function memberJoined(int $actor): self
    {
        return new self(self::MEMBER_JOINED, $actor);
    }

    /** No `v`, for `avatar_changed`'s reason: the content is fetched, not replayed. */
    public static function descriptionChanged(int $actor): self
    {
        return new self(self::DESCRIPTION_CHANGED, $actor);
    }

    public static function permissionsChanged(int $actor, string $setting, bool $value): self
    {
        return new self(self::PERMISSIONS_CHANGED, $actor, value: $setting.'='.($value ? 'on' : 'off'));
    }

    /**
     * The stored body.
     *
     * Byte-identical for identical inputs regardless of the acting client's locale,
     * `Accept-Language`, or the server's own locale: there is no formatting, no translation and
     * no float in it.
     */
    public function body(): string
    {
        $body = ['k' => $this->kind, 'a' => $this->actor];

        if ($this->targets !== []) {
            $body['t'] = $this->targets;
        }

        if ($this->role !== null) {
            $body['r'] = $this->role;
        }

        if ($this->value !== null) {
            $body['v'] = $this->value;
        }

        return json_encode(
            $body,
            JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES | JSON_THROW_ON_ERROR,
        );
    }
}
