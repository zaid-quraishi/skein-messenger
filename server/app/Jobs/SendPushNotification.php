<?php

declare(strict_types=1);

namespace App\Jobs;

use App\Support\EventLog;
use DateTimeInterface;
use Illuminate\Contracts\Queue\ShouldBeUnique;
use Illuminate\Contracts\Queue\ShouldQueue;
use Illuminate\Foundation\Queue\Queueable;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\DB;
use Kreait\Firebase\Contract\Messaging;
use Kreait\Firebase\Exception\Messaging\AuthenticationError;
use Kreait\Firebase\Exception\Messaging\InvalidArgument;
use Kreait\Firebase\Exception\Messaging\InvalidMessage;
use Kreait\Firebase\Exception\Messaging\NotFound;
use Kreait\Firebase\Exception\Messaging\QuotaExceeded;
use Kreait\Firebase\Exception\Messaging\ServerError;
use Kreait\Firebase\Exception\Messaging\ServerUnavailable;
use Kreait\Firebase\Messaging\CloudMessage;
use Throwable;

/**
 * One content-free wake, to one device.
 *
 * `ShouldBeUnique` keyed on device+conversation over a twenty-second window does two jobs at
 * once: it collapses a burst of messages in one conversation into a single wake, and it absorbs
 * a `FanOutMessage` retry without producing a second push.
 *
 * The job re-reads the device at execution time and returns immediately if it has been revoked
 * or has lost its token, so push work queued before a revocation is discarded rather than
 * dispatched.
 */
class SendPushNotification implements ShouldBeUnique, ShouldQueue
{
    use Queueable;

    /** Unbounded attempts; retryUntil() is the only bound. */
    public int $tries = 0;

    public const TYPE_MESSAGE = 'm';

    /**
     * A LINK wake: `{"t":"l"}`, dispatched to the account's other devices when a pairing
     * completes. It carries no conversation and therefore no `cid` -- there is no conversation
     * involved in a linking, and inventing one would be content this notification is required
     * not to have.
     */
    public const TYPE_LINK = 'l';

    /**
     * A read wake: `{"t":"r","read_cid":…}`, sent to the reader's own devices with no live
     * socket after a read that moved their watermark, so a phone in a pocket clears the
     * notification for a chat read elsewhere.
     *
     * It is DISPATCHED only as `SendReadWake`, which owns its rate bound (a debounce, because a
     * unique lock bounds nothing once the job has run) and runs this class's `handle()` to
     * send. This class owns what the wake says and how a failed send is treated.
     */
    public const TYPE_READ = 'r';

    /**
     * `$clientId` is a trace field and nothing else -- it is never sent to FCM, never
     * influences the payload, and is not part of uniqueId().
     */
    public function __construct(
        public readonly int $deviceId,
        public readonly ?int $conversationId = null,
        public readonly ?string $clientId = null,
        public readonly string $type = self::TYPE_MESSAGE,
    ) {
        $this->onQueue('push');
    }

    public function uniqueId(): string
    {
        return "push:{$this->deviceId}:{$this->conversationId}";
    }

    public function uniqueFor(): int
    {
        return 20;
    }

    public function retryUntil(): DateTimeInterface
    {
        return Carbon::now()->addSeconds((int) config('skein.push.retry_window'));
    }

    public function handle(Messaging $messaging): void
    {
        $device = DB::selectOne(
            'SELECT id, push_token, revoked_at FROM devices WHERE id = :id',
            ['id' => $this->deviceId],
        );

        if ($device === null || $device->revoked_at !== null || $device->push_token === null) {
            return;
        }

        $token = (string) $device->push_token;

        $read = $this->type === self::TYPE_READ;

        $message = CloudMessage::new()
            ->withToken($token)
            ->withAndroidConfig([
                // A read wake is NORMAL under its own key: see TYPE_READ.
                'priority' => $read ? 'NORMAL' : 'HIGH',
                'ttl' => ((int) config('skein.push.ttl')).'s',
                'collapse_key' => config($read ? 'skein.push.read_collapse_key' : 'skein.push.collapse_key'),
            ])
            ->withData($this->data());

        try {
            $messaging->send($message);

            EventLog::write('fanout.push.sent', [
                'client_id' => $this->clientId,
                'recipient_device_id' => $this->deviceId,
                'conversation_id' => $this->conversationId,
                'token_hash' => self::hash($token),
            ]);
        } catch (NotFound|InvalidArgument|InvalidMessage $e) {
            // UNREGISTERED / INVALID_ARGUMENT on the token: the token is dead. Clear it, but
            // leave revoked_at and the Sanctum token untouched -- the device is fine, its FCM
            // registration is not.
            $this->clearToken($token);

            EventLog::warn('fanout.push.failed', [
                'client_id' => $this->clientId,
                'recipient_device_id' => $this->deviceId,
                'token_hash' => self::hash($token),
                'fcm_error' => class_basename($e),
                'token_action' => 'cleared',
            ]);
        } catch (ServerUnavailable|ServerError|QuotaExceeded $e) {
            // Transient provider failure. Retry with backoff bounded by retryUntil, and DO NOT
            // touch the stored token.
            EventLog::warn('fanout.push.failed', [
                'client_id' => $this->clientId,
                'recipient_device_id' => $this->deviceId,
                'token_hash' => self::hash($token),
                'fcm_error' => class_basename($e),
                'token_action' => 'none',
            ]);

            $this->release($this->backoffSeconds());
        } catch (AuthenticationError|Throwable $e) {
            // 401/403 on the service account -- clock skew, key rotation -- and anything
            // unclassified: an operator problem, not a device problem. Retry twice, then fail
            // loudly to failed_jobs rather than silently clearing a perfectly good token.
            EventLog::warn('fanout.push.failed', [
                'client_id' => $this->clientId,
                'recipient_device_id' => $this->deviceId,
                'token_hash' => self::hash($token),
                'fcm_error' => class_basename($e),
                'token_action' => 'none',
            ]);

            if ($this->attempts() >= 3) {
                throw $e;
            }

            $this->release($this->backoffSeconds());
        }
    }

    /**
     * The whole payload, and it is an ALLOW-LIST per type rather than a base array with keys
     * added to it: the property that two payloads for a one-character and a 4000-character
     * message are byte-identical is only worth anything if a future wake kind cannot quietly
     * append a field to it.
     *
     * @return array<string, string>
     */
    private function data(): array
    {
        return match ($this->type) {
            self::TYPE_LINK => ['t' => self::TYPE_LINK],
            self::TYPE_READ => ['t' => self::TYPE_READ, 'read_cid' => (string) $this->conversationId],
            default => ['t' => self::TYPE_MESSAGE, 'cid' => (string) $this->conversationId],
        };
    }

    /**
     * Exponential, bounded by retryUntil: once the window elapses the job is abandoned and
     * delta sync converges the device on its next connection.
     */
    private function backoffSeconds(): int
    {
        return min(300, 5 * (2 ** max($this->attempts() - 1, 0)));
    }

    private function clearToken(string $token): void
    {
        DB::update(
            'UPDATE devices SET push_token = NULL, updated_at = now()
              WHERE id = :id AND push_token = :token',
            ['id' => $this->deviceId, 'token' => $token],
        );
    }

    /**
     * Logs carry a hash, never the token: an FCM token is a credential that can wake a device.
     */
    private static function hash(string $token): string
    {
        return substr(hash('sha256', $token), 0, 16);
    }
}
