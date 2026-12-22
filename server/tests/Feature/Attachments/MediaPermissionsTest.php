<?php

declare(strict_types=1);

use Illuminate\Support\Facades\File;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;

/*
 * nginx, not PHP, reads the bytes of every upload (X-Accel-Redirect), and it runs as its own
 * user inside www-data's group. A directory only its owner can enter is a 403 on every photo,
 * which no test through the controller can see: there is no nginx in the suite.
 */

it('stores media where the web server\'s group can read it and nobody else can', function () {
    $root = sys_get_temp_dir().'/skein-media-'.Str::uuid();
    $disk = Storage::build([...config('filesystems.disks.local'), 'root' => $root]);

    try {
        $disk->put('att/7f/photo.jpg', 'bytes');
        clearstatcache();

        expect(fileperms($root.'/att') & 0777)->toBe(0750)
            ->and(fileperms($root.'/att/7f') & 0777)->toBe(0750)
            ->and(fileperms($root.'/att/7f/photo.jpg') & 0040)->toBe(0040);
    } finally {
        File::deleteDirectory($root);
    }
});
