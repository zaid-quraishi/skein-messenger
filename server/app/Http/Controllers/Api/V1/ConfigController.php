<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Http\Controllers\Controller;
use Illuminate\Http\JsonResponse;

/**
 * Clients are told the socket host here rather than compiling it in, so the WebSocket endpoint
 * can move without a Play Store release.
 *
 * Only the *public* Reverb app key is exposed. The app id and secret are server-side
 * credentials and never appear in this payload.
 */
class ConfigController extends Controller
{
    public function __invoke(): JsonResponse
    {
        return response()->json([
            'protocol_version' => config('skein.protocol_version'),

            /*
             * The public origin the web client is served from.
             *
             * Both clients build a group's invite link as `{web_url}/app/join/{code}` -- the
             * phone shows and shares that URL, and the browser reads exactly that one path at
             * boot to preview a join.
             */
            'web_url' => rtrim((string) config('app.url'), '/'),

            /*
             * What an Android client is told about its own updates.
             *
             * Served rather than compiled in for the reason every other value here is: it can
             * move without a Play Store release -- which is the whole point, since the thing it
             * describes IS a Play Store release. A client compiled with its own idea of the
             * current version could only ever be as current as itself.
             */
            'update' => [
                'android' => [
                    'min_build' => config('skein.update.android.min_build'),
                    'latest_build' => config('skein.update.android.latest_build'),
                    'download_url' => config('skein.update.android.download_url'),
                ],
            ],

            'ws' => [
                'key' => config('reverb.client.key'),
                'host' => config('reverb.client.host'),
                'port' => config('reverb.client.port'),
                'scheme' => config('reverb.client.scheme'),
            ],
            'limits' => [
                'body_max_codepoints' => config('skein.body_max_codepoints'),
                'sync_limit_max' => config('skein.sync.limit_max'),
                'sync_max_cursors' => config('skein.sync.max_cursors'),
                'heartbeat_interval' => config('skein.presence.heartbeat_interval'),

                /*
                 * The media caps. This endpoint exists so a cap can move without a Play Store
                 * release and therefore be relaxed during an incident; a cap compiled into the
                 * client is one that cannot. Three integers on a response fetched once per
                 * launch, and they are what let the device pre-check a 9 MB original before
                 * staging it instead of pushing twenty megabytes off a phone to be told 413.
                 *
                 * `image_max_bytes` is the image arm of `skein.media.caps`, which is where the
                 * per-kind byte table lives; the other two are the pixel bounds the client
                 * mirrors when it decides whether to downscale before uploading.
                 */
                'image_max_bytes' => config('skein.media.caps.image'),
                'image_max_edge' => config('skein.media.image_max_edge'),
                'thumb_max_edge' => config('skein.media.thumb_max_edge'),
            ],
        ]);
    }
}
