<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Actions\Messaging\SendMessage;
use App\Data\SendMessageData;
use App\Exceptions\ApiException;
use Illuminate\Console\Command;
use Throwable;

class BurstSend extends Command
{
    protected $signature = 'skein:burst-send
        {--conversation= : Conversation id to send into}
        {--sender= : User id to send as}
        {--device= : Optional sender device id}
        {--count=1 : How many messages to send}
        {--client-id-prefix= : UUIDv5-style deterministic prefix; defaults to a fresh random one}
        {--body-prefix=burst : Text placed before the index in each body}
        {--start=1 : First index, so several runs can share a prefix without colliding}
        {--type=text : text, media or voice}
        {--attachment-ids= : Comma-separated attachment ids, consumed one per message in order}';

    protected $description = 'Send N messages through the SendMessage action (conformance harness + concurrency suite)';

    public function handle(): int
    {
        $conversationId = (int) $this->option('conversation');
        $senderId = (int) $this->option('sender');
        $count = (int) $this->option('count');
        $start = (int) $this->option('start');
        $deviceId = $this->option('device') !== null ? (int) $this->option('device') : null;

        if ($conversationId <= 0 || $senderId <= 0 || $count <= 0) {
            $this->error('--conversation, --sender and a positive --count are required.');

            return self::INVALID;
        }

        // A random prefix by default so two unrelated runs never collide; a supplied one makes
        // the client_ids deterministic and therefore replayable across processes, which is the
        // whole duplicate variant.
        $prefix = (string) ($this->option('client-id-prefix') ?: bin2hex(random_bytes(8)));
        $bodyPrefix = (string) $this->option('body-prefix');

        /*
         * Media support. The ids are supplied rather than created here because an attachment
         * must be committed before a child process can see it, and because the two callers want
         * opposite things from the list: the race test hands the same ids to both processes so
         * exactly one of each pair may bind, and the seq-integrity variant hands each process
         * its own so every send is expected to succeed. One option expresses both.
         */
        $type = (string) $this->option('type');
        $attachmentIds = array_values(array_filter(
            explode(',', (string) $this->option('attachment-ids')),
            static fn (string $id) => $id !== '',
        ));

        if (! in_array($type, ['text', 'media', 'voice'], true)) {
            $this->error('--type must be text, media or voice.');

            return self::INVALID;
        }

        if ($type !== 'text' && count($attachmentIds) < $count) {
            $this->error('--type='.$type." needs at least {$count} --attachment-ids.");

            return self::INVALID;
        }

        $sender = app(SendMessage::class);
        $failures = 0;

        for ($i = $start; $i < $start + $count; $i++) {
            $clientId = self::clientId($prefix, $i);

            try {
                $result = $sender->handle(new SendMessageData(
                    conversationId: $conversationId,
                    senderId: $senderId,
                    senderDeviceId: $deviceId,
                    clientId: $clientId,
                    type: $type,
                    // A voice message carries no body at all; a media caption is optional, and
                    // omitting it keeps the preview a bare marker so the denormalisation
                    // invariant stays checkable.
                    body: $type === 'text' ? "{$bodyPrefix} {$i}" : null,
                    attachmentId: $type === 'text' ? null : (int) $attachmentIds[$i - $start],
                ));

                $d = $result['d'];

                $this->line(implode("\t", [
                    'ACK',
                    $clientId,
                    (string) $d['message_id'],
                    (string) $d['seq'],
                    (string) $d['rev'],
                    (string) $d['created_at'],
                    $result['deduped'] ? '1' : '0',
                ]));
            } catch (ApiException $e) {
                $failures++;
                $this->line("ERR\t{$clientId}\t{$e->errorCode->value}\t{$e->getMessage()}");
            } catch (Throwable $e) {
                // Never swallowed and never retried. A 40P01 here means the standing
                // lock-order invariant has been broken, and the whole point of the concurrency
                // suite is that it shows up.
                $failures++;
                $this->line("ERR\t{$clientId}\tserver_error\t".str_replace(["\n", "\t"], ' ', $e->getMessage()));
            }
        }

        if ($failures > 0) {
            $this->error("{$failures} of {$count} sends failed.");

            return self::FAILURE;
        }

        return self::SUCCESS;
    }

    /**
     * A syntactically valid UUID derived from the prefix and index, so the same (prefix,
     * index) always produces the same client_id in every process. `client_id` is declared
     * `uuid` in the schema, so a plain "prefix-3" string would be rejected by the column, not
     * by our validation.
     */
    public static function clientId(string $prefix, int $index): string
    {
        $hex = substr(hash('sha256', $prefix.':'.$index), 0, 32);

        return sprintf(
            '%s-%s-4%s-8%s-%s',
            substr($hex, 0, 8),
            substr($hex, 8, 4),
            substr($hex, 13, 3),
            substr($hex, 17, 3),
            substr($hex, 20, 12),
        );
    }
}
