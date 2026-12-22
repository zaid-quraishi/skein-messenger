<?php

declare(strict_types=1);

namespace App\Http\Controllers;

use Illuminate\Http\JsonResponse;

/**
 * `GET /.well-known/assetlinks.json` -- the Digital Asset Links statement that lets Android
 * verify this host's App Links.
 *
 * What FETCHES IT: Play and the device itself, at install and on every update, over https,
 * anonymously, following no redirect, and insisting on `application/json`. A statement behind a
 * credential, behind a redirect, or served as `text/plain` is a statement that does not exist
 * -- and the only symptom is that `https://{host}/app/u/{handle}` opens the browser instead of
 * the app, with nothing in any log to say why. That is the whole reason this route sits outside
 * every group in `routes/api.php`.
 */
class AssetLinksController extends Controller
{
    public function __invoke(): JsonResponse
    {
        // A LIST of statements, holding one. The verifier reads an array here, and `config()`
        // guarantees the fingerprint list is a list too -- see the `android` block in
        // config/skein.php for why that is not automatic.
        $statement = [[
            'relation' => ['delegate_permission/common.handle_all_urls'],
            'target' => [
                'namespace' => 'android_app',
                'package_name' => (string) config('skein.android.package'),
                'sha256_cert_fingerprints' => (array) config('skein.android.cert_sha256'),
            ],
        ]];

        $headers = [
            /*
             * An hour. The document changes only when a signing key is added or rotated, and
             * the verifier re-fetches on install and on update rather than on a schedule -- so
             * a stale hour costs nothing, and a device installing right after a rotation is
             * correct within one. `public` because there is nothing here that is not public:
             * it names an app and the fingerprints of certificates whose whole purpose is to
             * be published.
             */
            'Cache-Control' => 'public, max-age=3600',
        ];

        /*
         * Unescaped slashes. `\/` is legal JSON and every conformant parser reads it as `/`,
         * so this changes nothing for the verifier -- it is for the OPERATOR, who debugs App
         * Links by curling this URL and comparing it with Google's documented example. A
         * relation that reads `delegate_permission\/common.handle_all_urls` invites exactly
         * the doubt this document must never invite.
         */
        return response()->json($statement, 200, $headers, JSON_UNESCAPED_SLASHES);
    }
}
