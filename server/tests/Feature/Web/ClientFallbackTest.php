<?php

declare(strict_types=1);

/*
 * The client mount's fallback, under both web servers this product runs on
 *
 * `routes/web.php`'s fallback answers two questions about a path nothing else matched: is it
 * the client's, and is it a server prefix that must never be answered with a page of HTML. Both
 * answers are derived from the REQUEST LINE rather than from `$request->path()`, and this file
 * is why.
 *
 * PHP's built-in web server -- what `php artisan serve` runs -- resolves a URI against the
 * document root before it hands anything to the router script.
 */

/**
 * The `$_SERVER` PHP's built-in web server writes for a deep path under a directory it can
 * resolve an index file in.
 */
function builtInServerVars(string $mountRelativePathInfo): array
{
    return [
        'SCRIPT_NAME' => '/app/index.html',
        'SCRIPT_FILENAME' => public_path('app/index.html'),
        'PHP_SELF' => '/app/index.html'.$mountRelativePathInfo,
    ];
}

beforeEach(function () {
    // The bundle is gitignored, so a checkout that has not run the front-end build has nothing
    // to route TO. The claim here is about routing.
    if (! is_file(public_path('app/index.html'))) {
        test()->markTestSkipped('front-end bundle not built in this checkout');
    }
});

it('serves the client document for every path the client-side router owns', function (string $path, string $pathInfo) {
    // The nginx shape: the whole path arrives, SCRIPT_NAME is /index.php.
    $this->get($path)->assertOk();

    // The `php artisan serve` shape: same path, truncated $_SERVER.
    $this->call('GET', $path, [], [], [], builtInServerVars($pathInfo))->assertOk();
})->with([
    'the mount itself' => ['/app', ''],
    'the mount with its slash' => ['/app/', '/'],
    'a conversation deep link' => ['/app/c/42', '/c/42'],
    'an invite link' => ['/app/join/abcdefgh1234', '/join/abcdefgh1234'],
    'a path the router has not invented yet' => ['/app/whatever/else', '/whatever/else'],
]);

it('answers a query string on a client path with the client', function () {
    // `parse_url` reads the path out of the request line; the query is not part of the guard's
    // question and must not break it.
    $this->get('/app/join/abcdefgh1234?from=share')->assertOk();
});

it('never answers a server-owned prefix with the client', function (string $path) {
    $response = $this->get($path);

    // "Not answered by the client" rather than "404": `storage/` has Laravel's signed-URL disk
    // route behind it and refuses an unsigned path its own way. What must be true of all of
    // them is that the bundle never replies.
    expect($response->getStatusCode())->toBeGreaterThanOrEqual(400, "{$path} was answered rather than refused")
        ->and($response->getContent())->not->toContain('<div id="root">');
})->with(['/api/v1/typo', '/api/nope', '/storage/nope', '/webhooks/nope', '/horizon/nope']);

it('still refuses everything outside the mount', function (string $path) {
    $this->get($path)->assertNotFound();
})->with(['/nonsense', '/appx', '/appx/join/abcdefgh1234', '/join/abcdefgh1234', '/c/42']);

it('refuses a server prefix even when the built-in server truncates the path', function () {
    // The mirror image of the defect: if the guard read a truncated path, a request whose
    // remainder happens to spell a client path would be served the bundle from outside the
    // mount.
    $this->call('GET', '/nonsense/c/42', [], [], [], builtInServerVars('/c/42'))->assertNotFound();
    $this->call('GET', '/api/v1/typo', [], [], [], builtInServerVars('/v1/typo'))->assertNotFound();
});
