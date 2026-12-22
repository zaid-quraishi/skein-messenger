<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Actions\Messaging\ReactMessage;
use App\Exceptions\ApiException;
use Illuminate\Console\Command;
use Throwable;

class BurstReact extends Command
{
    protected $signature = 'skein:burst-react
        {--message-ids= : Comma-separated message ids, one operation per id, in order}
        {--user= : User id to react as}
        {--op=set : set or clear}
        {--emoji-index= : Index into EMOJI that every set carries; omit to rotate so no operation is a no-op}
        {--passes=1 : How many times to walk the id list}';

    /**
     * The rotation, and the vocabulary the concurrency suite asserts against. Six values, so
     * consecutive passes over one id never repeat.
     *
     * @var list<string>
     */
    public const EMOJI = ['👍', '❤️', '😂', '😮', '😢', '🙏'];

    protected $description = 'Set or clear reactions through the ReactMessage action (concurrency suite)';

    public function handle(): int
    {
        $userId = (int) $this->option('user');
        $op = (string) $this->option('op');
        $passes = (int) $this->option('passes');
        $fixedIndex = $this->option('emoji-index');
        $fixed = $fixedIndex === null || $fixedIndex === ''
            ? null
            : (self::EMOJI[(int) $fixedIndex] ?? null);

        if ($fixedIndex !== null && $fixedIndex !== '' && $fixed === null) {
            $this->error('--emoji-index must be between 0 and '.(count(self::EMOJI) - 1).'.');

            return self::INVALID;
        }

        $messageIds = array_values(array_filter(
            explode(',', (string) $this->option('message-ids')),
            static fn (string $id) => $id !== '',
        ));

        if ($userId <= 0 || $messageIds === [] || $passes < 1 || ! in_array($op, ['set', 'clear'], true)) {
            $this->error('--user, --message-ids, a positive --passes and --op=set|clear are required.');

            return self::INVALID;
        }

        $react = app(ReactMessage::class);
        $failures = 0;
        $step = 0;

        for ($pass = 0; $pass < $passes; $pass++) {
            foreach ($messageIds as $rawId) {
                $messageId = (int) $rawId;
                $emoji = $fixed ?? self::EMOJI[$step % count(self::EMOJI)];
                $step++;

                try {
                    $result = $op === 'clear'
                        ? $react->clear($messageId, $userId)
                        : $react->set($messageId, $userId, $emoji);

                    $this->line(implode("\t", [
                        'OK',
                        $op,
                        (string) $messageId,
                        $op === 'clear' ? '' : $emoji,
                        (string) $result['d']['rev'],
                    ]));
                } catch (ApiException $e) {
                    $this->line(implode("\t", [
                        'ERR', $op, (string) $messageId, $e->errorCode->value,
                        implode(',', array_map(
                            fn (string $field, mixed $rules) => $field.':'.implode('|', (array) $rules),
                            array_keys($e->fields),
                            array_values($e->fields),
                        )),
                    ]));
                } catch (Throwable $e) {
                    // Never swallowed and never retried.
                    $failures++;
                    $this->line("ERR\t{$op}\t{$messageId}\tserver_error\t".str_replace(["\n", "\t"], ' ', $e->getMessage()));
                }
            }
        }

        if ($failures > 0) {
            $this->error("{$failures} operation(s) failed for reasons other than an API refusal.");

            return self::FAILURE;
        }

        return self::SUCCESS;
    }
}
