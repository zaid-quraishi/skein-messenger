<?php

declare(strict_types=1);

namespace App\Exceptions;

use App\Support\ErrorCode;
use RuntimeException;

/**
 * The one exception the action layer throws. It carries an ErrorCode and nothing else that a
 * client can see -- the message, status and retry hint are all derived from the code by the
 * single render closure in bootstrap/app.php, so no action can invent a second error shape.
 */
class ApiException extends RuntimeException
{
    /**
     * Named `errorCode`, not `code`: PHP's own Exception already declares a non-readonly
     * `$code`, and redeclaring it as readonly is a fatal error.
     *
     * `$fields` is `mixed`-valued rather than `list<string>`-valued because of
     * `attachmentTooLarge()`: a validation failure's value is a list of messages, but a cap is
     * a NUMBER the client formats ("max 25 MB"), and shipping it as `["25000000"]` would make
     * every reader parse a string out of a one-element array to get it back. Everything a
     * validator produces is still `list<string>` and still renders identically.
     *
     * @param  array<string, mixed>  $fields
     */
    public function __construct(
        public readonly ErrorCode $errorCode,
        public readonly array $fields = [],
        public readonly ?int $retryAfter = null,
    ) {
        parent::__construct($errorCode->message());
    }

    public static function notFound(): self
    {
        return new self(ErrorCode::NotFound);
    }

    /** @param  array<string, mixed>  $fields */
    public static function validation(array $fields = []): self
    {
        return new self(ErrorCode::ValidationFailed, $fields);
    }

    /*
     * The four attachment factories. Named rather than reached through `of(ErrorCode::…)` so
     * that the call sites in the binding and download paths read as the four outcomes they
     * are, and so grep finds every producer of each code.
     */

    /**
     * A nonexistent attachment, another user's, and one whose unbound TTL has passed all raise
     * THIS, identically. There is deliberately no argument to distinguish them: the
     * classification and every field must match, or a caller learns which of the three it hit
     * and the endpoint becomes an oracle for what other people have uploaded.
     */
    public static function attachmentNotFound(): self
    {
        return new self(ErrorCode::AttachmentNotFound);
    }

    /** Already bound to a different message. The binding is once and forever. */
    public static function attachmentConflict(): self
    {
        return new self(ErrorCode::AttachmentConflict);
    }

    /**
     * The original was reclaimed by the budget. Raised from the send-binding path and the
     * download route alike -- one condition, one code, so the client's "render the evicted
     * state" rule is keyed on one thing.
     */
    public static function attachmentEvicted(): self
    {
        return new self(ErrorCode::AttachmentEvicted);
    }

    /**
     * Carries the derived kind and its cap in bytes so a client can render "Too large to send
     * (max 25 MB)" without hard-coding a number that lives in `config/skein.php`. The kind is
     * the one the SERVER derived from the bytes, not the one the client declared -- an image
     * declared `document` is refused against the 10 MB image cap, and saying so is the
     * difference between a usable message and a confusing one.
     */
    public static function attachmentTooLarge(string $kind, int $capBytes): self
    {
        return new self(ErrorCode::AttachmentTooLarge, [
            'kind' => $kind,
            'cap_bytes' => $capBytes,
        ]);
    }

    /**
     * The message exists and its content was destroyed. Raised from the react path's failure
     * probe only, and deliberately NOT folded into `notFound()`: a client's outbox reconciles
     * to this one -- it drops the optimistic chip the tombstone was going to remove anyway --
     * and logs a 404, which on a react means a defect or a race. One code for both would make
     * those two indistinguishable.
     */
    public static function messageGone(): self
    {
        return new self(ErrorCode::MessageGone);
    }

    public static function locked(int $retryAfter): self
    {
        return new self(ErrorCode::AccountLocked, retryAfter: $retryAfter);
    }

    public static function rateLimited(int $retryAfter): self
    {
        return new self(ErrorCode::RateLimited, retryAfter: $retryAfter);
    }

    public static function of(ErrorCode $code): self
    {
        return new self($code);
    }
}
