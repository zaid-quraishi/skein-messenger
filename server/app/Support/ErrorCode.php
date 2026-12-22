<?php

declare(strict_types=1);

namespace App\Support;

/**
 * The fixed error code set. Every failure the API emits is one of these, rendered through the
 * single envelope in bootstrap/app.php:
 *
 * {"error":{"code","message","fields","retry_after"}}
 *
 * The classification matters to the client's outbox as much as to the user: 4xx other than 429
 * is permanent and the outbox item must be dropped; 429 and 5xx are retryable.
 */
enum ErrorCode: string
{
    case InvalidRequest = 'invalid_request';
    case Unauthenticated = 'unauthenticated';
    case InvalidCode = 'invalid_code';
    case ProfileRequired = 'profile_required';
    case NotFound = 'not_found';
    case UsernameTaken = 'username_taken';
    case ProfileAlreadyComplete = 'profile_already_complete';
    case ValidationFailed = 'validation_failed';
    case UsernameReserved = 'username_reserved';
    case AccountLocked = 'account_locked';
    case RateLimited = 'rate_limited';
    case ServerError = 'server_error';

    case AttachmentNotFound = 'attachment_not_found';
    case AttachmentConflict = 'attachment_conflict';
    case AttachmentEvicted = 'attachment_evicted';
    case AttachmentTooLarge = 'attachment_too_large';

    /*
     * message_gone 410 the message exists and its content was destroyed
     *
     * The alternative was folding a tombstone into the 404 every other "you may not touch this
     * message" refusal already answers.
     */
    case MessageGone = 'message_gone';

    /**
     * A vote arriving after the poll's author closed it.
     *
     * 409 and deliberately not 404: unlike every refusal folded into `not_found`, this one
     * tells the voter nothing they were not already shown — they are looking at the poll, and
     * its closure is a fact the next sync carries anyway. It is a distinct code rather than a
     * 404 for the reason `message_gone` is: the client acts on it, by re-rendering the poll as
     * closed instead of logging a race it cannot explain.
     */
    case PollClosed = 'poll_closed';

    /*
     * pin_required 409 the code was VALID and was deliberately not consumed; the account has a
     * second factor and the client must resubmit the same code with the PIN. 409 because it is
     * a state conflict the caller resolves with more information, not a failure of what was
     * sent. pin_invalid 401 a valid code with a wrong PIN. Distinct from `invalid_code` because
     * the client is standing in a different screen: "re-enter the emailed code" and "re-enter
     * your PIN" are different remedies, and one code for both would leave the PIN screen unable
     * to tell its own failure from the code expiring under it.
     */
    case PinRequired = 'pin_required';
    case PinInvalid = 'pin_invalid';

    public function status(): int
    {
        return match ($this) {
            self::InvalidRequest => 400,
            self::Unauthenticated, self::InvalidCode, self::PinInvalid => 401,
            self::ProfileRequired => 403,
            self::NotFound, self::AttachmentNotFound => 404,
            self::UsernameTaken, self::ProfileAlreadyComplete, self::AttachmentConflict, self::PollClosed, self::PinRequired => 409,
            self::AttachmentEvicted, self::MessageGone => 410,
            self::AttachmentTooLarge => 413,
            self::ValidationFailed, self::UsernameReserved => 422,
            self::AccountLocked => 423,
            self::RateLimited => 429,
            self::ServerError => 500,
        };
    }

    /**
     * The message is derived from the code, never from the exception, so no stack trace,
     * storage identifier or provider name can reach a client.
     */
    public function message(): string
    {
        return match ($this) {
            self::InvalidRequest => 'The request could not be understood.',
            self::Unauthenticated => 'Authentication is required.',
            self::InvalidCode => 'That code is not valid.',
            self::ProfileRequired => 'Complete your profile to continue.',
            self::NotFound => 'Not found.',
            self::UsernameTaken => 'That username is already taken.',
            self::ProfileAlreadyComplete => 'This profile is already complete.',
            self::ValidationFailed => 'The submitted data is not valid.',
            self::UsernameReserved => 'That username is reserved.',
            self::AccountLocked => 'Too many failed attempts. Try again later.',
            self::RateLimited => 'Too many requests.',
            self::ServerError => 'An unexpected error occurred.',
            /*
             * `attachment_not_found` says the same thing for a nonexistent id, another user's
             * attachment and one whose 24-hour unbound TTL has passed.
             */
            self::AttachmentNotFound => 'That attachment is not available.',
            self::AttachmentConflict => 'That attachment is already attached to a message.',
            self::AttachmentEvicted => 'That attachment is no longer available.',
            self::AttachmentTooLarge => 'That file is too large.',
            /*
             * Past tense, like `attachment_evicted` and unlike `not_found`: the message
             * existed, the caller has almost certainly seen it, and what changed is that
             * somebody deleted it. Saying "not found" would describe a state the caller can
             * verify is false by looking at their own screen.
             */
            self::MessageGone => 'That message has been deleted.',
            self::PollClosed => 'That poll is closed.',
            self::PinRequired => 'This account requires its PIN to sign in.',
            self::PinInvalid => 'That PIN is not correct.',
        };
    }

    /**
     * Retryable by the client outbox: 429 and 5xx. Everything else is permanent and the outbox
     * item must be dropped.
     */
    public function retryable(): bool
    {
        return $this->status() === 429 || $this->status() >= 500;
    }

    /** Best-effort mapping for framework exceptions that carry only a status. */
    public static function fromStatus(int $status): self
    {
        return match ($status) {
            400 => self::InvalidRequest,
            401 => self::Unauthenticated,
            403 => self::ProfileRequired,
            404 => self::NotFound,
            409 => self::UsernameTaken,
            /*
             * 413 has exactly one producer in this system -- the upload cap -- so the
             * best-effort mapping is exact rather than best-effort. It matters because PHP's
             * own `post_max_size` overflow and Symfony's `PostTooLargeException` both surface
             * as a framework exception carrying only a status, and without this arm they fell
             * through to `invalid_request`: a client told its 26 MB video was malformed rather
             * than too big, which is a different remedy.
             */
            413 => self::AttachmentTooLarge,
            422 => self::ValidationFailed,
            423 => self::AccountLocked,
            429 => self::RateLimited,
            default => $status >= 500 ? self::ServerError : self::InvalidRequest,
        };
    }
}
