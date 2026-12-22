<?php

declare(strict_types=1);

namespace Tests\Support;

use App\Models\Attachment;
use Illuminate\Contracts\Filesystem\Filesystem;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;

final class Sweeps
{
    /**
     * Put the bytes on disk that a factory row only claims to have.
     *
     * `AttachmentFactory` writes a plausible `storage_key` and `size` and no file, which is
     * right for a schema or binding test and wrong for a sweep: the whole subject here is
     * whether the right files disappear.
     */
    public static function withFiles(Attachment $attachment): Attachment
    {
        $disk = self::disk();

        if ($attachment->storage_key !== null) {
            $disk->put($attachment->storage_key, 'original');
        }

        if ($attachment->thumb_key !== null) {
            $disk->put($attachment->thumb_key, 'thumb');
        }

        return $attachment;
    }

    public static function liveBytes(): int
    {
        return (int) DB::scalar(<<<'SQL'
            SELECT coalesce(sum(size), 0)
              FROM (SELECT storage_key, max(size) AS size
                      FROM attachments
                     WHERE storage_key IS NOT NULL
                  GROUP BY storage_key) t
        SQL);
    }

    public static function disk(): Filesystem
    {
        return Storage::disk((string) config('skein.media.disk'));
    }

    /**
     * The structured log files this process writes to, and no others.
     *
     * The distinction is the whole point. Under `--parallel` each worker writes to
     * `skein-p{TEST_TOKEN}-DATE.log` (see the `skein` channel in config/logging.php), and a
     * helper that globbed `skein*.log` would capture every worker's lines as if they were its
     * own. That is not hypothetical: SharedBytesEvictionTest asserts one reclamation and saw
     * five, having counted four the run before.
     *
     * @return array<int, string>
     */
    public static function logFiles(): array
    {
        $base = self::logBase();

        return array_merge(
            glob(storage_path("logs/{$base}.log")) ?: [],
            glob(storage_path("logs/{$base}-[0-9]*.log")) ?: [],
        );
    }

    /**
     * Today's structured log for this process, plus the undated file.
     *
     * Narrower than `logFiles()` on purpose, for callers that decode every line into memory.
     *
     * @return array<int, string>
     */
    public static function logFilesToday(): array
    {
        $base = self::logBase();

        return array_values(array_filter([
            storage_path("logs/{$base}-".date('Y-m-d').'.log'),
            storage_path("logs/{$base}.log"),
        ], 'is_file'));
    }

    /**
     * `skein`, or `skein-p{TEST_TOKEN}` inside a `--parallel` worker.
     *
     * Mirrors the `skein` channel's path in config/logging.php. The two must agree: the
     * channel decides where lines are WRITTEN and this decides where they are looked for, and
     * a mismatch is a test that reads an empty file and passes for the wrong reason.
     */
    private static function logBase(): string
    {
        $token = getenv('TEST_TOKEN');

        return 'skein'.($token === false || $token === '' ? '' : "-p{$token}");
    }

    /**
     * Everything written to the structured log during `$work`.
     *
     * Reads the rendered bytes rather than spying on the logger on purpose: "no line carries a
     * body, a caption, a preview or any file content" is a claim about what lands on disk, and
     * a spy would assert it one layer above the formatter that could reintroduce it.
     */
    public static function logDuring(callable $work): string
    {
        $before = [];

        foreach (self::logFiles() as $file) {
            $before[$file] = filesize($file) ?: 0;
        }

        $work();

        $after = '';

        foreach (self::logFiles() as $file) {
            $handle = fopen($file, 'rb');
            fseek($handle, $before[$file] ?? 0);
            $after .= (string) stream_get_contents($handle);
            fclose($handle);
        }

        return $after;
    }
}
