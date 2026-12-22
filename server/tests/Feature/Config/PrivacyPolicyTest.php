<?php

declare(strict_types=1);

/*
 * GET /privacy
 *
 * It has the property that makes a route worth a test even when it renders a static page: WHEN
 * it IS wrong, NOTHING says so HERE. A middleware that pulled it behind `auth`, a view rename,
 * a fallback route that swallowed the path -- each produces the same single symptom, and the
 * symptom appears in somebody else's system. An application store rejects a listing whose
 * policy link does not resolve, weeks after the deploy, and a person on the consent screen taps
 * a link that 404s at the exact moment they are deciding whether to trust the app.
 */

it('serves the policy to a caller with no credential', function (): void {
    $this->get('/privacy')
        ->assertOk()
        ->assertSee('Privacy', escape: false);
});

/*
 * The number on the page and the number written into `users.consent_version` have to be the
 * same one, or "this user agreed to version 2" names a document nobody can produce. One config
 * value feeds both; this is the assertion that keeps it that way when somebody later gives the
 * page its own constant.
 */
it('renders the same consent version the consent record stores', function (): void {
    config()->set('skein.consent_version', 7);

    $this->get('/privacy')->assertOk()->assertSee('Version 7');

    ['token' => $token] = signIn();
    // Posts the version explicitly: an omitted version now defaults to 1, which would not
    // discharge an obligation configured at 7. This call is standing in for the client, which
    // renders "Version 7" on the same page this test just asserted and posts the version it
    // actually showed.
    $this->withToken($token)->postJson('/api/v1/me/consent', ['version' => 7])
        ->assertOk()
        ->assertJsonPath('consent_version', 7);
});

it('says on its face that it is not yet a reviewed policy', function (): void {
    $this->get('/privacy')
        ->assertOk()
        ->assertSee('has not been reviewed by a lawyer', escape: false);
});

it('does not claim nobody at Skein can listen to a call', function (): void {
    $this->get('/privacy')->assertOk()
        ->assertDontSee('Nobody at Skein can listen', escape: false)
        ->assertDontSee('not a promise about our conduct', escape: false)
        ->assertSee('encrypted directly between the two devices', escape: false);
});

it('does not claim the notification the user sees carries no message text', function (): void {
    $this->get('/privacy')->assertOk()
        ->assertDontSee('Notifications carry no message content', escape: false)
        ->assertDontSee('which is why they are kept empty', escape: false)
        ->assertSee('carries no message text', escape: false);
});

it('names every category of data it stores, not a partial list', function (): void {
    $this->get('/privacy')->assertOk()
        ->assertSee('IP address', escape: false)
        ->assertSee('user agent', escape: false)
        ->assertSee('drafts', escape: false)
        ->assertSee('calls', escape: false)
        ->assertSee('push', escape: false);
});

it('does not claim deleting the account removes everything', function (): void {
    $this->get('/privacy')->assertOk()
        ->assertDontSee('removes your account and its content', escape: false)
        ->assertSee('stay in the conversations you sent them to', escape: false);
});

/*
 * Quiet consent -- the version bump and the how-you-agree section
 *
 * New words need a new number, and the two facts under test are the two that the
 * blocking-screen removal made possible to get wrong silently: the page has to actually say
 * how agreement now works (there is no other screen left that says it), and it must never gain
 * a claim the removal of that screen would make tempting to add -- "quiet" is not licence for
 * "reassuring but untrue". `common-mistakes`'s whole argument, applied to this page.
 */

it('is at Version 2, and explains how agreement now works', function (): void {
    // Whitespace folded, so re-wrapping the prose is not a regression.
    $page = preg_replace('/\s+/u', ' ', (string) $this->get('/privacy')->assertOk()->getContent());

    expect($page)
        ->toContain('Version 2')
        ->toContain('you continue past the sign-in screen')
        ->toContain('on which of your devices')
        ->toContain('a short notice that links to the new version')
        ->toContain('Continuing to use Skein after that notice means you agree');
});

it('makes none of the encrypted/private/cannot-read claims the removed disclosure screen never made either', function (): void {
    $response = $this->get('/privacy')->assertOk();

    $response->assertDontSee('end-to-end', escape: false);
    $response->assertDontSee('end to end', escape: false);
    $response->assertDontSee('cannot read', escape: false);
    $response->assertDontSee("can't read", escape: false);
    $response->assertDontSee('encrypted at rest', escape: false);
});

it('serves the same policy in Hindi at the same version, with no credential', function (): void {
    config()->set('skein.consent_version', 7);

    $this->get('/privacy?lang=hi')->assertOk()
        ->assertSee('<html lang="hi">', escape: false)
        ->assertSee('संस्करण 7', escape: false)
        ->assertSee('किसी वकील ने इसकी समीक्षा नहीं की है', escape: false);
});

it('has every section in Hindi that it has in English, including how you agree', function (): void {
    // Whitespace folded, so a phrase the prose happens to wrap still matches.
    $en = preg_replace('/\s+/u', ' ', (string) $this->get('/privacy')->assertOk()->getContent());
    $hi = preg_replace('/\s+/u', ' ', (string) $this->get('/privacy?lang=hi')->assertOk()->getContent());

    expect(substr_count($en, '<h2>'))->toBe(6);
    expect(substr_count($hi, '<h2>'))->toBe(substr_count($en, '<h2>'));

    expect($hi)
        ->toContain('सर्वर उन्हें पढ़ सकता है')
        ->toContain('दोनों डिवाइसों के बीच सीधे एन्क्रिप्ट')
        ->toContain('IP पता')
        ->toContain('180 दिनों')
        ->toContain('दूसरे लोगों के इतिहास तक नहीं पहुँचता')
        ->toContain('साइन-इन स्क्रीन से आगे बढ़ते हैं')
        ->toContain('एक छोटा नोटिस दिखाता है')
        ->toContain('इस्तेमाल जारी रखने का मतलब है कि आप नए संस्करण से सहमत हैं');
});

it('makes no end-to-end, cannot-read or at-rest claim in Hindi either', function (): void {
    // Folded, so a claim cannot hide across a line break.
    $hi = preg_replace('/\s+/u', ' ', (string) $this->get('/privacy?lang=hi')->assertOk()->getContent());

    foreach (['end-to-end', 'end to end', 'cannot read', "can't read", 'encrypted at rest',
        'एंड-टू-एंड', 'एंड टू एंड', 'नहीं पढ़ सकते', 'नहीं पढ़ सकता'] as $claim) {
        expect($hi)->not->toContain($claim);
    }

    // And the true statement is there, so this fence cannot pass against an empty page.
    expect($hi)->toContain('जिसे हमारा सर्वर पढ़ सकता है');
});

it('links each language to the other, and serves English for any other lang', function (): void {
    $this->get('/privacy')->assertOk()
        ->assertSee('<html lang="en">', escape: false)
        ->assertSee('href="?lang=hi"', escape: false);

    $this->get('/privacy?lang=hi')->assertOk()
        ->assertSee('href="?lang=en"', escape: false);

    $this->get('/privacy?lang=xx')->assertOk()
        ->assertSee('<html lang="en">', escape: false)
        ->assertSee('Version 2', escape: false);
});
