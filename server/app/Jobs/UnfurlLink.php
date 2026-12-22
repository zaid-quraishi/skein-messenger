<?php

declare(strict_types=1);

namespace App\Jobs;

use App\Support\EventLog;
use App\Support\ImageProcessor;
use App\Support\LinkImage;
use App\Support\SafeUrlFetcher;
use App\Support\Text;
use DOMDocument;
use DOMXPath;
use finfo;
use Illuminate\Contracts\Queue\ShouldQueue;
use Illuminate\Foundation\Queue\Queueable;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use RuntimeException;
use Throwable;

/**
 * The link preview: fetched after the acknowledgement, written with a `rev` bump, and NOT an
 * edit.
 */
class UnfurlLink implements ShouldQueue
{
    use Queueable;

    /**
     * The only retry, and the reason `link_previews` needs no `attempts` column. See the class
     * docblock.
     */
    public int $tries = 2;

    /** The page. The image's allowlist is `ImageProcessor::FAMILIES`. */
    private const PAGE_TYPES = ['text/html', 'application/xhtml+xml'];

    public function __construct(public readonly int $messageId)
    {
        $this->onQueue('default');
    }

    public function handle(SafeUrlFetcher $fetcher): void
    {
        $message = DB::selectOne(
            'SELECT id, conversation_id, body, deleted_at FROM messages WHERE id = :id',
            ['id' => $this->messageId],
        );

        if ($message === null || $message->deleted_at !== null || $message->body === null) {
            return;
        }

        $url = self::firstUrl((string) $message->body);

        if ($url === null) {
            return;
        }

        /*
         * The PK makes a second preview a 23505 rather than a second card, which is the
         * migration's stated intent and is kept. This probe is what stops a retry after a
         * committed-but-unacknowledged run from taking that error as a failed job: the work is
         * already done, so there is nothing to do and nothing to report.
         */
        if (DB::selectOne('SELECT 1 FROM link_previews WHERE message_id = :id', ['id' => $this->messageId]) !== null) {
            return;
        }

        $host = (string) (parse_url($url, PHP_URL_HOST) ?: '');

        $page = $fetcher->fetch($url, self::PAGE_TYPES);

        if ($page === null) {
            $this->log('refused', $host);

            return;
        }

        $metadata = self::parse($page['body']);

        if ($metadata['title'] === null && $metadata['description'] === null && $metadata['image'] === null) {
            $this->log('no_metadata', $host);

            return;
        }

        $imageKey = $metadata['image'] === null
            ? null
            : $this->storeImage($fetcher, $metadata['image'], $page['url']);

        /*
         * The URL stored is the one the SENDER wrote, not the end of the redirect chain. The
         * card sits under a bubble that shows that text, and a card naming somewhere the user
         * never typed reads as a rewrite of their message -- it would also put an attacker's
         * final hop, chosen after the fact, into a row the product renders.
         */
        $this->write($message, $url, $metadata, $imageKey);

        $this->log('ok', $host);
    }

    /** @param  array{title: ?string, description: ?string, image: ?string}  $metadata */
    private function write(object $message, string $url, array $metadata, ?string $imageKey): void
    {
        DB::transaction(function () use ($message, $url, $metadata, $imageKey): void {
            /*
             * `last_rev` and `updated_at`, and NOTHING ELSE -- no `last_message_preview`,
             * which `EditMessage` and `DeleteMessage` both refresh here and which item 4 of
             * the "not an edit" list forbids. `updated_at` moves because every other
             * allocation in the system moves it and a conversation whose `last_rev` advanced
             * without it would be a state nothing else in the product produces.
             */
            $allocation = DB::selectOne(<<<'SQL'
                UPDATE conversations
                   SET last_rev = last_rev + 1, updated_at = now()
                 WHERE id = :cid
                   AND EXISTS (SELECT 1 FROM messages
                                WHERE id = :mid AND deleted_at IS NULL)
                RETURNING last_rev AS rev
            SQL, ['cid' => $message->conversation_id, 'mid' => $message->id]);

            if ($allocation === null) {
                return;
            }

            // `rev` alone. Not `edited_at`, not `body`, not `seq`.
            $updated = DB::update(
                'UPDATE messages SET rev = :rev WHERE id = :id AND deleted_at IS NULL',
                ['rev' => $allocation->rev, 'id' => $message->id],
            );

            if ($updated === 0) {
                throw new RuntimeException('message vanished between the rev allocation and its update');
            }

            DB::insert(<<<'SQL'
                INSERT INTO link_previews (message_id, url, title, description, image_key)
                VALUES (:id, :url, :title, :description, :image_key)
            SQL, [
                'id' => $message->id,
                'url' => $url,
                'title' => $metadata['title'],
                'description' => $metadata['description'],
                'image_key' => $imageKey,
            ]);
        }, attempts: 1);
    }

    /**
     * The first `http://` or `https://` URL in the body, and no other.
     *
     * One fetch per message whatever the body contains: a paste of forty links is one preview,
     * because one card is what a bubble renders and one fetch is what bounds the work a single
     * send can cause. The bound is structural -- `preg_match`, not `preg_match_all` with a
     * slice.
     *
     * Trailing punctuation is trimmed because "see https://example.com." is how people write,
     * and `example.com.` is a different host.
     */
    private static function firstUrl(string $body): ?string
    {
        if (preg_match('~https?://[^\s<>"\'\x{00A0}'.Text::BIDI.']+~iu', $body, $match) !== 1) {
            return null;
        }

        $url = rtrim($match[0], '.,;:!?)]}\'"');

        return $url === '' ? null : $url;
    }

    /**
     * `og:title` / `og:description` / `og:image`, with `<title>` as the title's fallback,
     * bounded ON INGEST.
     *
     * `DOMDocument`, not a regex and not a dependency. It is core, it does not execute
     * anything, and `LIBXML_NONET` is set so a crafted doctype cannot make the parser itself
     * fetch a URL -- which would be an SSRF vector inside the SSRF guard's own output.
     *
     * @return array{title: ?string, description: ?string, image: ?string}
     */
    private static function parse(string $html): array
    {
        $document = new DOMDocument;

        $previous = libxml_use_internal_errors(true);

        $document->loadHTML(
            '<?xml encoding="utf-8" ?>'.$html,
            LIBXML_NOERROR | LIBXML_NOWARNING | LIBXML_NONET,
        );

        libxml_clear_errors();
        libxml_use_internal_errors($previous);

        $xpath = new DOMXPath($document);

        $title = self::meta($xpath, 'og:title')
            ?? self::text($xpath->query('//title')?->item(0)?->textContent);

        return [
            'title' => self::bound($title, (int) config('skein.preview.title_max')),
            'description' => self::bound(self::meta($xpath, 'og:description'), (int) config('skein.preview.description_max')),
            // Raw here and absolutised where it is fetched, against the page's FINAL url
            // rather than the sender's: a relative `og:image` is relative to wherever the
            // document was actually served from.
            'image' => self::meta($xpath, 'og:image'),
        ];
    }

    private static function meta(DOMXPath $xpath, string $property): ?string
    {
        $nodes = $xpath->query(
            sprintf('//meta[(@property=%1$s or @name=%1$s)][@content]', '"'.$property.'"'),
        );

        return self::text($nodes?->item(0)?->attributes?->getNamedItem('content')?->nodeValue);
    }

    private static function text(?string $value): ?string
    {
        $value = trim((string) $value);

        return $value === '' ? null : $value;
    }

    private static function bound(?string $value, int $max): ?string
    {
        return $value === null ? null : mb_substr($value, 0, $max);
    }

    /**
     * The `og:image`, fetched under the same rules as the page, re-encoded through the
     * product's own pipeline, and stored under `link/{ab}/{uuid}`.
     *
     * A failure here is NOT fatal: the preview is written without an image, because a card with
     * a title and no picture is a card and a message with no card is a regression. Every arm of
     * this method therefore returns `null` rather than throwing.
     */
    private function storeImage(SafeUrlFetcher $fetcher, string $imageUrl, string $pageUrl): ?string
    {
        $absolute = self::absolutise($imageUrl, $pageUrl);

        if ($absolute === null) {
            return null;
        }

        $image = $fetcher->fetch($absolute, ImageProcessor::FAMILIES);

        if ($image === null) {
            return null;
        }

        $path = tempnam(sys_get_temp_dir(), 'skein-preview');

        if ($path === false) {
            return null;
        }

        try {
            file_put_contents($path, $image['body']);

            $sniffed = (new finfo(FILEINFO_MIME_TYPE))->file($path);

            if ($sniffed === false || ! ImageProcessor::isImage($sniffed)) {
                return null;
            }

            $size = @getimagesize($path);

            if ($size === false || (int) config('skein.media.max_pixels') < $size[0] * $size[1]) {
                return null;
            }

            $processed = ImageProcessor::reencode($path, $sniffed, (int) config('skein.media.thumb_max_edge'));

            $key = LinkImage::newKey();

            return Storage::disk((string) config('skein.media.disk'))->put($key, $processed['bytes']) === false
                ? null
                : $key;
        } catch (Throwable) {
            // Undecodable, unwritable, or anything else a stranger's bytes can do. The preview
            // survives without its picture.
            return null;
        } finally {
            @unlink($path);
        }
    }

    /**
     * Relative `og:image` values are the common case, and resolving them against the page's
     * own final URL is the only correct base.
     */
    private static function absolutise(string $candidate, string $base): ?string
    {
        if (preg_match('~^[a-z][a-z0-9+.\-]*://~i', $candidate) === 1) {
            return $candidate;
        }

        $parts = @parse_url($base);

        if ($parts === false || ! isset($parts['scheme'], $parts['host'])) {
            return null;
        }

        $origin = $parts['scheme'].'://'.$parts['host'].(isset($parts['port']) ? ':'.$parts['port'] : '');

        if (str_starts_with($candidate, '//')) {
            return $parts['scheme'].':'.$candidate;
        }

        if (str_starts_with($candidate, '/')) {
            return $origin.$candidate;
        }

        $path = (string) ($parts['path'] ?? '/');

        return $origin.substr($path, 0, (int) strrpos($path, '/') + 1).$candidate;
    }

    private function log(string $outcome, string $host): void
    {
        EventLog::write('preview.unfurled', [
            'message_id' => $this->messageId,
            'outcome' => $outcome,
            'host' => $host,
        ]);
    }
}
