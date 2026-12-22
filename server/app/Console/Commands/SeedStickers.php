<?php

declare(strict_types=1);

namespace App\Console\Commands;

use Illuminate\Console\Command;
use Illuminate\Contracts\Filesystem\Filesystem;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use RuntimeException;

/**
 * `skein:seed-stickers` — the curated catalog, now MANIFEST-DRIVEN, reading
 * `tools/stickers/build.py`'s committed output (`resource_path('stickers/manifest.json')` by
 * default) instead of drawing its own art.
 */
class SeedStickers extends Command
{
    protected $signature = 'skein:seed-stickers {--manifest= : Path to the manifest.json to seed (defaults to the committed catalog)}';

    protected $description = 'Seed the sticker catalog from a manifest (idempotent by pack key; validates before writing anything)';

    private const STICKER_CAP_BYTES = 500 * 1024;

    private const THUMB_CAP_BYTES = 16 * 1024;

    public function handle(): int
    {
        $manifestPath = $this->option('manifest') ?? resource_path('stickers/manifest.json');

        if (! is_string($manifestPath) || ! is_file($manifestPath)) {
            $this->error("manifest not found: {$manifestPath}");

            return self::FAILURE;
        }

        $manifestDir = dirname($manifestPath);
        $manifest = json_decode((string) file_get_contents($manifestPath), true, flags: JSON_THROW_ON_ERROR);

        try {
            $this->validateManifest($manifest, $manifestDir);
            $diffs = $this->compareAgainstDatabase($manifest);
        } catch (RuntimeException $e) {
            $this->error($e->getMessage());

            return self::FAILURE;
        }

        $disk = Storage::disk((string) config('skein.media.disk'));

        $created = 0;
        $updated = 0;
        $retired = 0;
        $skipped = 0;

        foreach ($manifest['packs'] as $position => $pack) {
            $key = (string) $pack['key'];

            if (! isset($diffs['existing'][$key])) {
                $this->createPack($disk, $pack, $position + 1, $manifestDir);
                $created++;

                continue;
            }

            if ($this->updatePackFields($diffs['existing'][$key], $pack, $position + 1)) {
                $updated++;
            } else {
                $skipped++;
            }
        }

        foreach ($diffs['toRetire'] as $packId) {
            DB::table('sticker_packs')->where('id', $packId)->update(['listed' => false]);
            $retired++;
        }

        $skipped += count($diffs['alreadyRetired']);

        $this->line(sprintf('packs created=%d updated=%d retired=%d skipped=%d', $created, $updated, $retired, $skipped));

        return self::SUCCESS;
    }

    /**
     * Every file the manifest names, hashed, sized, dimension-checked and MIME-sniffed, before
     * anything is written. Throws naming the first thing wrong; nothing here touches the
     * database or the media disk.
     */
    private function validateManifest(mixed $manifest, string $manifestDir): void
    {
        if (! is_array($manifest) || ! isset($manifest['packs']) || ! is_array($manifest['packs'])) {
            throw new RuntimeException('manifest is malformed: no "packs" array');
        }

        $seenPackKeys = [];

        foreach ($manifest['packs'] as $pack) {
            foreach (['key', 'title', 'attribution', 'license_url', 'stickers'] as $field) {
                if (! isset($pack[$field])) {
                    throw new RuntimeException("manifest pack is missing '{$field}': ".json_encode($pack));
                }
            }

            $key = (string) $pack['key'];

            if (isset($seenPackKeys[$key])) {
                throw new RuntimeException("manifest names pack '{$key}' twice");
            }
            $seenPackKeys[$key] = true;

            if (trim((string) $pack['attribution']) === '' || trim((string) $pack['license_url']) === '') {
                throw new RuntimeException("pack '{$key}' has an empty attribution or license_url");
            }

            $seenSlugs = [];

            foreach ($pack['stickers'] as $sticker) {
                foreach (['slug', 'file', 'thumb', 'width', 'height', 'sha256', 'thumb_sha256'] as $field) {
                    if (! isset($sticker[$field])) {
                        throw new RuntimeException("pack '{$key}': a sticker is missing '{$field}': ".json_encode($sticker));
                    }
                }

                $slug = (string) $sticker['slug'];

                if (isset($seenSlugs[$slug])) {
                    throw new RuntimeException("pack '{$key}': sticker slug '{$slug}' appears twice");
                }
                $seenSlugs[$slug] = true;

                $this->validateStickerFile($key, $slug, $manifestDir, (string) $sticker['file'], (string) $sticker['sha256'], self::STICKER_CAP_BYTES, (int) $sticker['width'], (int) $sticker['height']);
                $this->validateStickerFile($key, $slug, $manifestDir, (string) $sticker['thumb'], (string) $sticker['thumb_sha256'], self::THUMB_CAP_BYTES);
            }
        }
    }

    /**
     * Existence, hash, size cap, and (for the main file) dimensions — plus the `image/*` MIME
     * guard every manifest file gets, main or thumbnail alike.
     */
    private function validateStickerFile(
        string $packKey,
        string $slug,
        string $manifestDir,
        string $relativeFile,
        string $expectedSha256,
        int $capBytes,
        ?int $expectedWidth = null,
        ?int $expectedHeight = null,
    ): void {
        $path = $manifestDir.DIRECTORY_SEPARATOR.$relativeFile;

        if (! is_file($path)) {
            throw new RuntimeException("pack '{$packKey}' sticker '{$slug}': file does not exist: {$relativeFile}");
        }

        $actualSha256 = hash_file('sha256', $path);

        if ($actualSha256 !== $expectedSha256) {
            throw new RuntimeException("pack '{$packKey}' sticker '{$slug}': {$relativeFile} sha256 is {$actualSha256}, manifest says {$expectedSha256}");
        }

        $size = filesize($path);

        if ($size === false || $size > $capBytes) {
            throw new RuntimeException("pack '{$packKey}' sticker '{$slug}': {$relativeFile} is ".($size === false ? 'unreadable' : "{$size} bytes").", over the {$capBytes}-byte cap");
        }

        $mime = $this->detectMime($path);

        if (! str_starts_with($mime, 'image/')) {
            throw new RuntimeException("pack '{$packKey}' sticker '{$slug}': {$relativeFile} is {$mime}, not an image");
        }

        if ($expectedWidth !== null && $expectedHeight !== null) {
            $dims = getimagesize($path);

            if ($dims === false || $dims[0] !== $expectedWidth || $dims[1] !== $expectedHeight) {
                $actual = $dims === false ? 'unreadable' : "{$dims[0]}x{$dims[1]}";

                throw new RuntimeException("pack '{$packKey}' sticker '{$slug}': {$relativeFile} is {$actual}, manifest says {$expectedWidth}x{$expectedHeight}");
            }
        }
    }

    private function detectMime(string $path): string
    {
        return (string) (new \finfo(FILEINFO_MIME_TYPE))->file($path);
    }

    /**
     * Read-only: for every manifest pack that already has a database row, checks its sticker
     * set against the manifest and throws naming the pack on any difference, before any pack is
     * written. Also collects which existing packs to retire, so retirement is decided once,
     * from one consistent snapshot.
     *
     * @return array{existing: array<string, object>, toRetire: list<int>, alreadyRetired: list<int>}
     */
    private function compareAgainstDatabase(array $manifest): array
    {
        $manifestKeys = array_map(static fn (array $p): string => (string) $p['key'], $manifest['packs']);

        $existingPacks = DB::table('sticker_packs')->get()->keyBy('key');
        $existing = [];
        $disk = Storage::disk((string) config('skein.media.disk'));

        foreach ($manifest['packs'] as $pack) {
            $key = (string) $pack['key'];
            $row = $existingPacks->get($key);

            if ($row === null) {
                continue;
            }

            $dbSlugs = DB::table('stickers')
                ->where('pack_id', $row->id)
                ->pluck('storage_key')
                ->map(static fn (string $storageKey): string => pathinfo($storageKey, PATHINFO_FILENAME))
                ->sort()
                ->values();

            $manifestSlugs = collect($pack['stickers'])->map(static fn (array $s): string => (string) $s['slug'])->sort()->values();

            if ($dbSlugs->all() !== $manifestSlugs->all()) {
                throw new RuntimeException(
                    "pack '{$key}': the manifest's sticker set differs from what is already seeded "
                    .'(a slug was added or removed). A changed set ships as a new pack key.'
                );
            }

            $bySlug = collect($pack['stickers'])->keyBy(static fn (array $s): string => (string) $s['slug']);

            $positionBySlug = [];

            foreach (array_values($pack['stickers']) as $index => $s) {
                $positionBySlug[(string) $s['slug']] = $index;
            }

            foreach (DB::table('stickers')->where('pack_id', $row->id)->get() as $stickerRow) {
                $slug = pathinfo((string) $stickerRow->storage_key, PATHINFO_FILENAME);
                $manifestSticker = $bySlug[$slug];

                $seededHash = hash('sha256', (string) $disk->get((string) $stickerRow->storage_key));

                if ($seededHash !== $manifestSticker['sha256']) {
                    throw new RuntimeException(
                        "pack '{$key}': sticker '{$slug}' already seeded with different bytes than the "
                        .'manifest now declares. A changed sticker ships as a new pack key.'
                    );
                }

                // The thumbnail is a SEPARATE file with its own hash column (`thumb_sha256`),
                // never derived from the main file's, so a rebuild that changes only the
                // thumbnail (a new crop, a re-encode at a different quality) has to be caught
                // here too -- otherwise the manifest could lie about what `/thumb` serves
                // while this command reports the pack unchanged.
                $seededThumbHash = hash('sha256', (string) $disk->get((string) $stickerRow->thumb_key));

                if ($seededThumbHash !== $manifestSticker['thumb_sha256']) {
                    throw new RuntimeException(
                        "pack '{$key}': sticker '{$slug}' thumbnail already seeded with different bytes "
                        .'than the manifest now declares. A changed sticker ships as a new pack key.'
                    );
                }

                // Everything else `createPack` writes onto the row from the manifest sticker.
                // `emoji` is normalised through the same `?? null` `createPack` uses, so a
                // manifest that drops the key entirely compares equal to a seeded null rather
                // than a false mismatch against "".
                $fields = [
                    'emoji' => $stickerRow->emoji === null ? null : (string) $stickerRow->emoji,
                    'animated' => (bool) $stickerRow->animated,
                    'width' => (int) $stickerRow->width,
                    'height' => (int) $stickerRow->height,
                    'position' => (int) $stickerRow->position,
                ];

                $wantedEmoji = $manifestSticker['emoji'] ?? null;

                $wanted = [
                    'emoji' => $wantedEmoji === null ? null : (string) $wantedEmoji,
                    'animated' => (bool) ($manifestSticker['animated'] ?? false),
                    'width' => (int) $manifestSticker['width'],
                    'height' => (int) $manifestSticker['height'],
                    'position' => $positionBySlug[$slug],
                ];

                $mismatched = [];

                foreach ($wanted as $field => $value) {
                    if ($fields[$field] !== $value) {
                        $mismatched[] = $field;
                    }
                }

                if ($mismatched !== []) {
                    throw new RuntimeException(
                        "pack '{$key}': sticker '{$slug}' already seeded with a different "
                        .implode(', ', $mismatched)
                        .' than the manifest now declares. A changed sticker ships as a new pack key.'
                    );
                }
            }

            $existing[$key] = $row;
        }

        $toRetire = [];
        $alreadyRetired = [];

        foreach ($existingPacks as $key => $row) {
            if (in_array($key, $manifestKeys, true)) {
                continue;
            }

            if ((bool) $row->listed) {
                $toRetire[] = (int) $row->id;
            } else {
                $alreadyRetired[] = (int) $row->id;
            }
        }

        return ['existing' => $existing, 'toRetire' => $toRetire, 'alreadyRetired' => $alreadyRetired];
    }

    private function createPack(Filesystem $disk, array $pack, int $position, string $manifestDir): void
    {
        $key = (string) $pack['key'];

        $files = [];

        foreach ($pack['stickers'] as $index => $sticker) {
            $mainPath = $manifestDir.DIRECTORY_SEPARATOR.$sticker['file'];
            $mainKey = 'stickers/'.$sticker['file'];
            $thumbKey = 'stickers/'.$sticker['thumb'];

            $mainBytes = file_get_contents($mainPath);
            $thumbBytes = file_get_contents($manifestDir.DIRECTORY_SEPARATOR.$sticker['thumb']);

            if ($disk->put($mainKey, $mainBytes) === false || $disk->put($thumbKey, $thumbBytes) === false) {
                throw new RuntimeException("failed writing {$mainKey} or {$thumbKey}; nothing recorded for pack '{$key}'");
            }

            $files[$index] = [
                'storage_key' => $mainKey,
                'thumb_key' => $thumbKey,
                'mime' => $this->detectMime($mainPath),
                'sticker' => $sticker,
            ];
        }

        DB::transaction(function () use ($key, $pack, $position, $files): void {
            $packId = DB::table('sticker_packs')->insertGetId([
                'key' => $key,
                'title' => $pack['title'],
                'position' => $position,
                'listed' => true,
                'attribution' => $pack['attribution'],
                'license_url' => $pack['license_url'],
                'license_text' => $pack['license_text'] ?? null,
            ]);

            foreach ($files as $index => $file) {
                $sticker = $file['sticker'];

                DB::table('stickers')->insert([
                    'pack_id' => $packId,
                    'position' => $index,
                    'storage_key' => $file['storage_key'],
                    'width' => (int) $sticker['width'],
                    'height' => (int) $sticker['height'],
                    'mime' => $file['mime'],
                    'thumb_key' => $file['thumb_key'],
                    'emoji' => $sticker['emoji'] ?? null,
                    'animated' => (bool) ($sticker['animated'] ?? false),
                ]);
            }
        });
    }

    /** Updates only the pack-level fields that changed. Never touches a sticker row. */
    private function updatePackFields(object $row, array $pack, int $position): bool
    {
        $current = [
            'title' => (string) $row->title,
            'position' => (int) $row->position,
            'listed' => (bool) $row->listed,
            'attribution' => (string) $row->attribution,
            'license_url' => (string) $row->license_url,
            'license_text' => $row->license_text === null ? null : (string) $row->license_text,
        ];

        $wanted = [
            'title' => (string) $pack['title'],
            'position' => $position,
            'listed' => true,
            'attribution' => (string) $pack['attribution'],
            'license_url' => (string) $pack['license_url'],
            'license_text' => $pack['license_text'] ?? null,
        ];

        $normalise = static fn (mixed $v): string => $v === null ? "\0" : (is_bool($v) ? ($v ? '1' : '0') : (string) $v);

        $changed = array_diff_assoc(array_map($normalise, $wanted), array_map($normalise, $current));

        if ($changed === []) {
            return false;
        }

        DB::table('sticker_packs')->where('id', $row->id)->update(array_intersect_key($wanted, $changed));

        return true;
    }
}
