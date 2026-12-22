<?php

use App\Http\Controllers\AssetLinksController;
use App\Http\Controllers\ReverbWebhookController;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\Route;

Route::redirect('/', '/app/')->name('spa');

/* Android App Links: the Digital Asset Links statement */
Route::get('/.well-known/assetlinks.json', AssetLinksController::class)
    ->withoutMiddleware('web')
    ->name('assetlinks');

Route::get('/privacy', fn (Request $request) => view('privacy', [
    'version' => (int) config('skein.consent_version'),
    'lang' => $request->query('lang') === 'hi' ? 'hi' : 'en',
]))->name('privacy');

/*
 * The catch-all, and the hazard it is written around
 *
 * A client-side router owns paths the server has never heard of, so an unmatched path under the
 * client's mount has to answer with the client's document. The naive version of that -- a bare
 * `Route::fallback()` returning the page -- IS A BUG WITH NO SYMPTOM:
 *
 * GET /api/v1/typo -> 200, and a page of HTML
 */
Route::fallback(function (Request $request) {
    $path = trim(rawurldecode((string) parse_url($request->getRequestUri(), PHP_URL_PATH)), '/');

    foreach (['api', 'storage', 'horizon', 'webhooks'] as $reserved) {
        abort_if($path === $reserved || str_starts_with($path, $reserved.'/'), 404);
    }

    // Everything the client-side router owns, and nothing else. A path outside the mount is
    // not the client's to answer for.
    abort_unless($path === 'app' || str_starts_with($path, 'app/'), 404);

    $index = public_path('app/index.html');

    // No bundle in this checkout: a 404 says so.
    abort_unless(is_file($index), 404);

    return response()->file($index);
});

/*
 * Reverb's Pusher-compatible occupancy webhooks. Deliberately outside the API group: it
 * authenticates with an HMAC over the raw body, not with a bearer token, and must not pass
 * through the api throttle or the device middleware.
 */
Route::post('/webhooks/reverb', ReverbWebhookController::class)->name('webhooks.reverb');
