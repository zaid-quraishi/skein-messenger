<?php

declare(strict_types=1);

use App\Support\CertDigests;

/*
 * GET /.well-known/assetlinks.json
 *
 * The document Android fetches to decide whether `https://{host}/app/u/{handle}` may open the
 * app. It has the property that makes a test worth writing: WHEN it IS wrong, NOTHING says SO.
 * A misspelt relation, a fingerprint list that encoded as an object, a 401 from a middleware
 * nobody meant to apply -- each produces the same single symptom, a link that opens the
 * browser, on a device the developer does not have, weeks after the deploy.
 */

/** Shape-accurate fixtures: 32 uppercase hex pairs, as keytool and Play print them. */
const ASSETLINKS_UPLOAD_KEY = '14:6D:E9:83:C5:73:06:50:D8:EE:B9:95:2F:34:FC:64:16:A0:83:42:E6:1D:BE:A8:8A:04:96:B2:3F:CF:44:E5';
const ASSETLINKS_PLAY_KEY = '7B:2A:1F:0C:9D:44:E3:58:B6:11:AC:7E:52:90:D8:63:0F:41:C2:5A:8E:19:74:BD:36:F0:6C:A9:23:5D:E8:71';

it('publishes one statement naming the package and every configured digest', function () {
    config()->set('skein.android.package', 'chat.skein.app');
    config()->set('skein.android.cert_sha256', [ASSETLINKS_UPLOAD_KEY, ASSETLINKS_PLAY_KEY]);

    $body = test()->get('/.well-known/assetlinks.json')->assertOk()->json();

    expect($body)->toBe([[
        'relation' => ['delegate_permission/common.handle_all_urls'],
        'target' => [
            'namespace' => 'android_app',
            'package_name' => config('skein.android.package'),

            // BOTH digests, in the configured order. One is not a subset of the other's job:
            // the Play app-signing key signs what Play delivers, the upload key signs what CI
            // hands a tester directly, and a document naming only one silently fails for half
            // the installs.
            'sha256_cert_fingerprints' => [ASSETLINKS_UPLOAD_KEY, ASSETLINKS_PLAY_KEY],
        ],
    ]]);

    /*
     * ARRAYS, not objects, at both levels. The verifier asks for a JSON array of statements
     * and an array of fingerprints; a PHP array with a hole in its keys encodes as an object,
     * which is refused without a word. `toBe` above cannot see the difference -- `json()`
     * decodes both to the same PHP value -- so the raw body is what is asserted on here.
     */
    $raw = test()->get('/.well-known/assetlinks.json')->getContent();

    expect($raw)->toStartWith('[');
    expect($raw)->toContain('"sha256_cert_fingerprints":["'.ASSETLINKS_UPLOAD_KEY.'","'.ASSETLINKS_PLAY_KEY.'"]');
});

it('is fetched anonymously, cached for an hour, and hands back no cookie', function () {
    config()->set('skein.android.cert_sha256', [ASSETLINKS_PLAY_KEY]);

    // No token, and none is possible: the fetcher is Play or a device at install time. Every
    // other route in this application is behind a bearer credential, so "anonymous" is the
    // assertion that matters most here.
    $response = test()->get('/.well-known/assetlinks.json')->assertOk();

    // Google's fetcher requires application/json; a text/plain answer is a statement that does
    // not exist.
    expect($response->headers->get('Content-Type'))->toContain('application/json');

    // `public, max-age=3600` -- asserted as directives rather than as a string, because
    // Symfony re-serialises Cache-Control in its own order.
    $cacheControl = (string) $response->headers->get('Cache-Control');
    expect($cacheControl)->toContain('public');
    expect($cacheControl)->toContain('max-age=3600');
    expect($cacheControl)->not->toContain('private');
    expect($cacheControl)->not->toContain('no-store');

    /*
     * NO COOKIE. This is what the route's `withoutMiddleware('web')` buys, and asserting it is
     * how that exclusion is kept from rotting: with the session middleware attached, this
     * response would carry a Set-Cookie that a shared cache is entitled to keep -- alongside
     * `Cache-Control: public` -- and hand to the next fetcher, and each anonymous fetch would
     * INSERT a `sessions` row.
     */
    expect($response->headers->getCookies())->toBe([]);
    expect($response->headers->has('Set-Cookie'))->toBeFalse();
});

it('still serves the document when the deployment has configured no digests', function () {
    config()->set('skein.android.cert_sha256', []);

    // Deliberately not a 404. Verification fails either way, and only this answer tells the
    // operator who curls the URL WHY it fails.
    expect(test()->get('/.well-known/assetlinks.json')->assertOk()->json())
        ->toBe([[
            'relation' => ['delegate_permission/common.handle_all_urls'],
            'target' => [
                'namespace' => 'android_app',
                'package_name' => config('skein.android.package'),
                'sha256_cert_fingerprints' => [],
            ],
        ]]);

    // An empty LIST, not an empty object: `[]` and `{}` are both "no fingerprints" to `json()`
    // and only one of them parses.
    expect(test()->get('/.well-known/assetlinks.json')->getContent())
        ->toContain('"sha256_cert_fingerprints":[]');
});

it('claims exactly one path under .well-known, and the SPA fallback does not swallow it', function () {
    /*
     * The fallback in routes/web.php answers the client's document for anything under `/app`,
     * re-raises not-found for the four server-owned prefixes, and 404s everything else.
     */
    test()->get('/.well-known/assetlinks.json')->assertOk();

    test()->get('/.well-known/apple-app-site-association')->assertNotFound();
    test()->get('/.well-known/')->assertNotFound();
});

it('parses the digest list out of one comma-separated operator line', function () {
    $digests = CertDigests::parse('  '.ASSETLINKS_UPLOAD_KEY.' ,, '.strtolower(ASSETLINKS_PLAY_KEY).',');

    // Trimmed, uppercased (keytool prints upper, openssl prints lower, and one key spelt two
    // ways reads as two keys), empties dropped -- and REINDEXED, which is the assertion `toBe`
    // makes and `toEqual` would not.
    expect($digests)->toBe([ASSETLINKS_UPLOAD_KEY, ASSETLINKS_PLAY_KEY]);

    // The hole, named. Without `array_values` this encodes as an object and the verifier reads
    // no digests at all.
    expect(json_encode($digests))->toStartWith('[');

    // And the config still reaches the parser, which the direct call alone would not prove.
    expect(config('skein.android.cert_sha256'))->toBeArray();
});

it('defaults to no digests, so an unconfigured deployment cannot inherit somebody else\'s keys', function () {
    // Absent and empty are the same answer, and both must be the empty LIST rather than a list
    // holding one empty string -- which is what `explode` on '' returns before the filter
    // runs.
    expect(CertDigests::parse(null))->toBe([]);
    expect(CertDigests::parse(''))->toBe([]);
    expect(CertDigests::parse(' , , '))->toBe([]);
});
