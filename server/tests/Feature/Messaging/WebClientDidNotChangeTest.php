<?php

declare(strict_types=1);

use App\Support\ErrorCode;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Tests\Feature\Attachments\MediaFixtures as Fx;
use Tests\Support\Media;

beforeEach(function (): void {
    Storage::fake('local');
});

/**
 * A value's SHAPE: every scalar leaf replaced by its type name, every key kept in wire order.
 *
 * Comparing shapes rather than key lists is what makes this file's central assertion mechanical
 * instead of a transcription. `expect(array_keys(...))` pins one level of one object and has to
 * be rewritten every time the wire grows a key; this compares two live responses to each other,
 * so it keeps holding as the contract evolves and fails the moment the two platforms diverge --
 * which is the only thing this suite is about.
 */
function webParityShape(mixed $value): mixed
{
    if (! is_array($value)) {
        return get_debug_type($value);
    }

    return array_map(webParityShape(...), $value);
}

/**
 * One account holding BOTH kinds of device, plus a peer to talk to.
 *
 * The browser is paired onto the phone's account rather than onto its own, because that is the
 * only way a `web` device comes into existence (`signInWeb()`'s docblock: the verification
 * path refuses `web` by rule) and because it is what makes the comparison honest -- same user,
 * same conversation, same limiter buckets, one variable.
 *
 * @return array{phone: string, browser: string, peer: string, user_id: int, peer_id: int, peer_username: string, cid: int, phone_device: int, browser_device: int}
 */
function webParityAccount(): array
{
    ['ravi' => $phone, 'asha' => $peer, 'ravi_id' => $userId, 'asha_id' => $peerId, 'cid' => $cid] = pair();

    $browser = signInWeb($phone);

    return [
        'phone' => $phone,
        'browser' => $browser['token'],
        'peer' => $peer,
        'user_id' => $userId,
        'peer_id' => $peerId,
        // Read back rather than spelled, because `createGroup()` names members by HANDLE and
        // the handle `pair()` chose is not this file's to know.
        'peer_username' => (string) DB::table('users')->where('id', $peerId)->value('username'),
        'cid' => $cid,
        'phone_device' => (int) DB::table('devices')
            ->where('user_id', $userId)->where('platform', 'android')->value('id'),
        'browser_device' => $browser['device_id'],
    ];
}

it('holds one account with a web device and an android device, and nothing else', function () {
    $account = webParityAccount();

    $devices = DB::table('devices')->where('user_id', $account['user_id'])
        ->orderBy('id')->pluck('platform', 'id')->all();

    // `signIn()` hardcodes `'platform' => 'android'` and MUST keep doing so -- the
    // verification path refuses `web` by rule, so pairing is the only way a web device comes
    // into existence. If this ever reads `['web', 'web']` the helper has been "simplified" and
    // every comparison below is comparing a browser to a browser.
    expect(array_values($devices))->toBe(['android', 'web'])
        ->and($devices[$account['phone_device']])->toBe('android')
        ->and($devices[$account['browser_device']])->toBe('web');
});

it('answers a web send with the shape and status it answers a phone send', function () {
    $account = webParityAccount();

    $phone = send($account['phone'], $account['cid'], 'the same words')->assertStatus(201);
    $browser = send($account['browser'], $account['cid'], 'the same words')->assertStatus(201);

    expect(webParityShape($browser->json()))->toBe(webParityShape($phone->json()))
        ->and(array_keys($browser->json()))->toBe(['v', 't', 'cid', 'd'])
        ->and(array_keys($browser->json('d')))->toBe(['client_id', 'message_id', 'seq', 'rev', 'created_at', 'album_id'])
        ->and($browser->json('t'))->toBe('msg.ack')
        // The response says nothing about what sent it. A client-visible platform would be the
        // first step towards a client-visible branch.
        ->and($browser->getContent())->not->toContain('platform')
        ->and($browser->getContent())->not->toContain('web');
});

it('answers a web contact card and location with the shapes it answers a phone one', function () {
    $account = webParityAccount();

    $card = static fn (string $token) => send($token, $account['cid'], '', null, [
        'd' => ['type' => 'contact', 'contact' => ['user_id' => $account['peer_id']]],
    ]);

    $phoneCard = $card($account['phone'])->assertStatus(201);
    $browserCard = $card($account['browser'])->assertStatus(201);

    expect(webParityShape($browserCard->json()))->toBe(webParityShape($phoneCard->json()));

    $pin = static fn (string $token) => send($token, $account['cid'], '', null, [
        'd' => ['type' => 'location', 'location' => ['lat' => 19.076, 'lng' => 72.8777]],
    ]);

    $phonePin = $pin($account['phone'])->assertStatus(201);
    $browserPin = $pin($account['browser'])->assertStatus(201);

    expect(webParityShape($browserPin->json()))->toBe(webParityShape($phonePin->json()));

    // The SIDECARS, not just the acknowledgements: the card resolves to the row the server
    // looked up and the coordinate is stored as sent, with the label null because neither
    // client sends one -- a place name would be a reverse-geocoding request to a third party,
    // which the renderer already refuses to make.
    $contactRow = DB::table('message_contacts')
        ->where('message_id', (int) $browserCard->json('d.message_id'))->first();
    $locationRow = DB::table('message_locations')
        ->where('message_id', (int) $browserPin->json('d.message_id'))->first();

    expect((int) $contactRow->user_id)->toBe($account['peer_id'])
        ->and($locationRow->label)->toBeNull()
        ->and(round((float) $locationRow->lat, 3))->toBe(19.076);
});

it('writes the same row for a web send as for a phone send, bar identity and ordering', function () {
    $account = webParityAccount();

    // The IDENTICAL body from both, so a difference in the diff below is a difference the
    // SERVER introduced rather than one the test asked for.
    $fromPhone = (int) send($account['phone'], $account['cid'], 'the same words')
        ->assertStatus(201)->json('d.message_id');
    $fromBrowser = (int) send($account['browser'], $account['cid'], 'the same words')
        ->assertStatus(201)->json('d.message_id');

    $phoneRow = (array) DB::table('messages')->find($fromPhone);
    $browserRow = (array) DB::table('messages')->find($fromBrowser);

    $differing = array_keys(array_diff_assoc($browserRow, $phoneRow));
    sort($differing);

    // Identity (`id`, `client_id`), ordering (`seq`, `rev`) and the sending device.
    // `sender_id`, `type`, `body`, `created_at`, `parent_message_id`, `edited_at` and
    // `deleted_at` are all equal, and `created_at` is equal rather than merely close because
    // `now()` is the TRANSACTION timestamp.
    expect($differing)->toBe(['client_id', 'id', 'rev', 'sender_device_id', 'seq'])
        ->and((int) $browserRow['sender_device_id'])->toBe($account['browser_device'])
        ->and((int) $phoneRow['sender_device_id'])->toBe($account['phone_device'])
        ->and(array_keys($phoneRow))->not->toContain('platform');
});

it('answers a web reply, edit and delete with the shapes it answers a phone one', function () {
    $account = webParityAccount();

    $parentForPhone = (int) send($account['peer'], $account['cid'], 'the original')->json('d.message_id');
    $parentForBrowser = (int) send($account['peer'], $account['cid'], 'the original')->json('d.message_id');

    $reply = static fn (string $token, int $parent) => send(
        $token,
        $account['cid'],
        'a reply',
        null,
        ['d' => ['type' => 'text', 'body' => 'a reply', 'parent_message_id' => $parent]],
    );

    $phoneReply = $reply($account['phone'], $parentForPhone)->assertStatus(201);
    $browserReply = $reply($account['browser'], $parentForBrowser)->assertStatus(201);

    expect(webParityShape($browserReply->json()))->toBe(webParityShape($phoneReply->json()));

    expect((int) DB::table('messages')->find((int) $browserReply->json('d.message_id'))->parent_message_id)
        ->toBe($parentForBrowser);

    // Each platform edits and deletes what it sent, which is also the authorisation rule -- so
    // the comparison stays one variable.
    $phoneEdit = test()->withToken($account['phone'])
        ->patchJson('/api/v1/messages/'.$phoneReply->json('d.message_id'), ['d' => ['body' => 'edited']])
        ->assertOk();
    $browserEdit = test()->withToken($account['browser'])
        ->patchJson('/api/v1/messages/'.$browserReply->json('d.message_id'), ['d' => ['body' => 'edited']])
        ->assertOk();

    expect(webParityShape($browserEdit->json()))->toBe(webParityShape($phoneEdit->json()))
        ->and($browserEdit->json('t'))->toBe('msg.edit');

    $phoneDelete = test()->withToken($account['phone'])
        ->deleteJson('/api/v1/messages/'.$phoneReply->json('d.message_id'))->assertOk();
    $browserDelete = test()->withToken($account['browser'])
        ->deleteJson('/api/v1/messages/'.$browserReply->json('d.message_id'))->assertOk();

    expect(webParityShape($browserDelete->json()))->toBe(webParityShape($phoneDelete->json()))
        ->and($browserDelete->json('t'))->toBe('msg.delete');
});

it('answers a web reaction and clear with the shapes it answers a phone one', function () {
    $account = webParityAccount();

    $forPhone = (int) send($account['peer'], $account['cid'], 'react to me')->json('d.message_id');
    $forBrowser = (int) send($account['peer'], $account['cid'], 'react to me too')->json('d.message_id');

    $phoneSet = react($account['phone'], $forPhone, "\u{1F44D}")->assertOk();
    $browserSet = react($account['browser'], $forBrowser, "\u{1F44D}")->assertOk();

    expect(webParityShape($browserSet->json()))->toBe(webParityShape($phoneSet->json()))
        ->and($browserSet->json('t'))->toBe('msg.react')
        // The reaction is the USER's, not the device's, on both platforms: the rider names a
        // `user_id` and there is nowhere for a device to appear.
        ->and($browserSet->json('d.reactions'))
        ->toBe([['user_id' => (string) $account['user_id'], 'emoji' => "\u{1F44D}"]]);

    $phoneClear = clearReaction($account['phone'], $forPhone)->assertOk();
    $browserClear = clearReaction($account['browser'], $forBrowser)->assertOk();

    expect(webParityShape($browserClear->json()))->toBe(webParityShape($phoneClear->json()))
        ->and($browserClear->json('d.reactions'))->toBe([]);
});

it('answers a web upload and bind with the shape it answers a phone one, and the same ten keys', function () {
    $account = webParityAccount();

    $upload = static fn (string $token) => Fx::post(
        $token,
        Fx::meta('image'),
        Fx::upload(Fx::jpeg(200, 150), 'p.jpg'),
        Fx::thumb(),
    );

    $phoneUpload = $upload($account['phone'])->assertCreated();
    $browserUpload = $upload($account['browser'])->assertCreated();

    expect(webParityShape($browserUpload->json()))->toBe(webParityShape($phoneUpload->json()));

    // The TWELVE KEYS, in order, named rather than counted -- `MessageSerialiser` keeps them in
    // one place precisely so a thirteenth has one place to appear, and a browser upload must
    // not be the thing that adds it.
    $ten = [
        'id', 'kind', 'mime', 'size', 'width', 'height', 'duration_ms', 'blurhash',
        'filename', 'animated', 'borderless', 'evicted',
    ];

    expect(array_keys($browserUpload->json('attachment')))->toBe($ten)
        ->and(array_keys($phoneUpload->json('attachment')))->toBe($ten);

    $phoneBind = Media::send($account['phone'], $account['cid'], (int) $phoneUpload->json('attachment.id'))
        ->assertStatus(201);
    $browserBind = Media::send($account['browser'], $account['cid'], (int) $browserUpload->json('attachment.id'))
        ->assertStatus(201);

    expect(webParityShape($browserBind->json()))->toBe(webParityShape($phoneBind->json()))
        ->and(array_keys($browserBind->json('d')))
        ->toBe(['client_id', 'message_id', 'seq', 'rev', 'created_at', 'album_id', 'attachment'])
        ->and(array_keys($browserBind->json('d.attachment')))->toBe($ten);

    // The binding itself: the browser's attachment points at the browser's message, and the
    // uploader is the account rather than the device.
    expect((int) DB::table('attachments')->find((int) $browserUpload->json('attachment.id'))->message_id)
        ->toBe((int) $browserBind->json('d.message_id'))
        ->and((int) DB::table('attachments')->find((int) $browserUpload->json('attachment.id'))->uploader_id)
        ->toBe($account['user_id']);
});

it('answers both watermarks and typing from a browser exactly as from a phone', function () {
    $account = webParityAccount();

    foreach (range(1, 4) as $i) {
        send($account['peer'], $account['cid'], "m{$i}")->assertStatus(201);
    }

    $cid = $account['cid'];

    foreach (['read', 'delivered', 'typing'] as $path) {
        $payload = $path === 'typing' ? ['d' => ['on' => true]] : ['d' => ['seq' => 4]];

        $phone = test()->withToken($account['phone'])
            ->postJson("/api/v1/conversations/{$cid}/{$path}", $payload)->assertNoContent();
        $browser = test()->withToken($account['browser'])
            ->postJson("/api/v1/conversations/{$cid}/{$path}", $payload)->assertNoContent();

        expect($browser->getStatusCode())->toBe($phone->getStatusCode())
            ->and($browser->getContent())->toBe($phone->getContent())
            ->and($browser->getContent())->toBe('');
    }

    // The watermark is the ACCOUNT's, not the device's: one row per participant, which is why
    // two devices of one user cannot disagree about what has been read, and why the browser
    // advancing it is not a second opinion.
    $watermark = DB::table('participants')
        ->where('conversation_id', $cid)->where('user_id', $account['user_id'])->get();

    expect($watermark)->toHaveCount(1)
        ->and((int) $watermark->first()->last_read_seq)->toBe(4)
        ->and((int) $watermark->first()->last_delivered_seq)->toBe(4);
});

/* 3. Deduplication is keyed on the sender, not on the device */

it('deduplicates a web send on client_id, byte-identically, advancing nothing', function () {
    $account = webParityAccount();

    $clientId = (string) Str::uuid();

    $first = send($account['browser'], $account['cid'], 'hey', $clientId)->assertStatus(201);
    $replay = send($account['browser'], $account['cid'], 'completely different', $clientId)->assertStatus(200);

    expect($replay->getContent())->toBe($first->getContent());

    $conversation = DB::table('conversations')->find($account['cid']);

    expect(DB::table('messages')->where('conversation_id', $account['cid'])->count())->toBe(1)
        ->and((int) $conversation->last_seq)->toBe(1)
        ->and((int) $conversation->last_rev)->toBe(1)
        ->and($conversation->last_message_preview)->toBe('hey');
});

it('deduplicates across the account\'s devices, because the key is the sender', function () {
    $account = webParityAccount();

    $clientId = (string) Str::uuid();

    // Composed in the browser...
    $browserSend = send($account['browser'], $account['cid'], 'composed in the browser', $clientId)
        ->assertStatus(201);

    // ...and retried from the PHONE. `messages_sender_client_unique` is `(sender_id,
    // client_id)`, so this is the same message rather than a second one -- and it is the
    // assertion that fails the day somebody "tightens" dedupe to `(sender_device_id,
    // client_id)`, which reads like a correctness improvement and is a duplicate-message bug
    // for every user who has two devices.
    $phoneRetry = send($account['phone'], $account['cid'], 'composed in the browser', $clientId)
        ->assertStatus(200);

    expect($phoneRetry->getContent())->toBe($browserSend->getContent())
        ->and(DB::table('messages')->where('conversation_id', $account['cid'])->count())->toBe(1)
        // The surviving row still names the BROWSER as its sending device: the dedupe probe
        // returns the original, it does not re-attribute it.
        ->and((int) DB::table('messages')
            ->where('conversation_id', $account['cid'])->value('sender_device_id'))
        ->toBe($account['browser_device']);

    // And the other direction, for the same reason.
    $phoneClientId = (string) Str::uuid();
    $phoneSend = send($account['phone'], $account['cid'], 'composed on the phone', $phoneClientId)
        ->assertStatus(201);

    expect(send($account['browser'], $account['cid'], 'composed on the phone', $phoneClientId)
        ->assertStatus(200)->getContent())->toBe($phoneSend->getContent())
        ->and(DB::table('messages')->where('conversation_id', $account['cid'])->count())->toBe(2);
});

/* 4. The frame set, the error codes, the platform branch, the limiter */

it('emits no messaging frame outside the twelve from the web messaging repertoire', function () {
    $account = webParityAccount();

    $recorder = recordBroadcasts();

    $cid = $account['cid'];
    $browser = $account['browser'];

    $first = (int) send($browser, $cid, 'one')->assertStatus(201)->json('d.message_id');

    send($browser, $cid, 'a reply', null, [
        'd' => ['type' => 'text', 'body' => 'a reply', 'parent_message_id' => $first],
    ])->assertStatus(201);

    test()->withToken($browser)->patchJson("/api/v1/messages/{$first}", ['d' => ['body' => 'one!']])->assertOk();

    $peerMessage = (int) send($account['peer'], $cid, 'from the peer')->assertStatus(201)->json('d.message_id');
    react($browser, $peerMessage, "\u{1F44D}")->assertOk();
    clearReaction($browser, $peerMessage)->assertOk();

    $upload = Fx::post($browser, Fx::meta('image'), Fx::upload(Fx::jpeg(200, 150), 'p.jpg'), Fx::thumb())
        ->assertCreated();
    Media::send($browser, $cid, (int) $upload->json('attachment.id'))->assertStatus(201);

    test()->withToken($browser)->postJson("/api/v1/conversations/{$cid}/delivered", ['d' => ['seq' => 4]])
        ->assertNoContent();
    test()->withToken($browser)->postJson("/api/v1/conversations/{$cid}/read", ['d' => ['seq' => 4]])
        ->assertNoContent();
    test()->withToken($browser)->postJson("/api/v1/conversations/{$cid}/typing", ['d' => ['on' => true]])
        ->assertNoContent();

    test()->withToken($browser)->deleteJson("/api/v1/messages/{$first}")->assertOk();

    $pollId = (int) send($browser, $cid, 'Chai or coffee?', null, [
        'd' => ['type' => 'poll', 'body' => 'Chai or coffee?', 'poll' => ['options' => ['Chai', 'Coffee']]],
    ])->assertStatus(201)->json('d.message_id');

    test()->artisan('skein:seed-stickers')->assertSuccessful();
    $stickerId = (int) DB::scalar('SELECT id FROM stickers ORDER BY id LIMIT 1');
    send($browser, $cid, '', null, [
        'd' => ['type' => 'sticker', 'sticker' => ['id' => $stickerId]],
    ])->assertStatus(201);
    test()->withToken($account['peer'])->putJson("/api/v1/messages/{$pollId}/vote", ['options' => [0]])->assertOk();
    test()->withToken($browser)->putJson("/api/v1/messages/{$pollId}/vote", ['options' => [1]])->assertOk();

    test()->withToken($browser)->putJson("/api/v1/messages/{$pollId}/pin")->assertOk();

    $beforeStar = count($recorder->sent);
    test()->withToken($browser)->putJson("/api/v1/messages/{$pollId}/star")->assertNoContent();
    test()->withToken($browser)->deleteJson("/api/v1/messages/{$pollId}/star")->assertNoContent();
    $starFrames = count($recorder->sent) - $beforeStar;

    send($browser, $cid, '', null, [
        'd' => ['type' => 'contact', 'contact' => ['user_id' => $account['peer_id']]],
    ])->assertStatus(201);
    send($browser, $cid, '', null, [
        'd' => ['type' => 'location', 'location' => ['lat' => 19.076, 'lng' => 72.8777]],
    ])->assertStatus(201);

    /*
     * Second -- and this is the larger growth -- the browser learned to ADMINISTER A group, and
     * an administration write is a messaging event.
     *
     * This file fences the CALL surface out to the calls suite on the grounds that it is not
     * messaging.
     */
    $group = (int) createGroup($account['phone'], [$account['peer_username']], 'Census group')
        ->assertCreated()->json('conversation.id');
    $peerId = $account['peer_id'];

    test()->withToken($browser)->putJson("/api/v1/conversations/{$group}/title", ['title' => 'Census group renamed'])
        ->assertNoContent();
    test()->withToken($browser)->putJson("/api/v1/conversations/{$group}/description", ['description' => 'renamed by a browser'])
        ->assertNoContent();
    test()->withToken($browser)->putJson("/api/v1/conversations/{$group}/permissions", [
        'setting' => 'members_can_send', 'value' => false,
    ])->assertNoContent();
    test()->withToken($browser)->putJson("/api/v1/conversations/{$group}/invite")->assertOk();
    test()->withToken($browser)->deleteJson("/api/v1/conversations/{$group}/invite")->assertNoContent();
    test()->withToken($browser)->putJson("/api/v1/conversations/{$group}/participants/{$peerId}/role", ['role' => 'admin'])
        ->assertNoContent();
    test()->withToken($browser)->deleteJson("/api/v1/conversations/{$group}/participants/{$peerId}")
        ->assertNoContent();

    expect(DB::table('messages')->where('conversation_id', $group)->where('type', 'system')->count())
        ->toBeGreaterThanOrEqual(5);

    $frames = array_values(array_unique(array_map(
        static fn (array $sent): string => ltrim((string) $sent['event'], '.'),
        $recorder->sent,
    )));

    sort($frames);

    $twelve = [
        'conn.close', 'conv.changed', 'delivered.update', 'msg.delete', 'msg.edit', 'msg.new',
        'pin.update', 'poll.update', 'read.update', 'reaction.update',
        'ticks.update', 'typing',
    ];

    expect($twelve)->toHaveCount(12)
        // The recorder DID fire, so "every frame is one of the twelve" is a fact about what
        // the browser caused rather than about a recorder that never ran -- which is the way
        // an assertion like this normally rots.
        ->and($frames)->not->toBe([])
        // The vote's own frame actually fired, so poll.update is in the list as a driven fact
        // rather than as an allowance nothing exercises.
        ->and($frames)->toContain('poll.update')
        ->and($frames)->toContain('pin.update')
        ->and($frames)->toContain('conv.changed')
        ->and($starFrames)->toBe(0)
        // The set difference rather than a loop, so a failure names the offending frame rather
        // than reprinting the twelve.
        ->and(array_values(array_diff($frames, $twelve)))->toBe([]);
});

it('keeps ErrorCode at twenty, with no case that names a client', function () {
    $codes = array_map(static fn (ErrorCode $case): string => $case->value, ErrorCode::cases());

    // Twenty, and none of them is `web_*` or `platform_*`.
    expect($codes)->toHaveCount(20);

    foreach ($codes as $code) {
        expect($code)->not->toContain('web')
            ->and($code)->not->toContain('platform')
            ->and($code)->not->toContain('browser')
            ->and($code)->not->toContain('android');
    }
});

it('branches nowhere on devices.platform, and names web in exactly one place', function () {
    $sources = [];

    /** @var SplFileInfo $file */
    foreach (new RecursiveIteratorIterator(new RecursiveDirectoryIterator(app_path())) as $file) {
        if ($file->isFile() && $file->getExtension() === 'php') {
            $sources[str_replace('\\', '/', $file->getPathname())] = (string) file_get_contents($file->getPathname());
        }
    }

    expect($sources)->not->toBe([]);

    $withLiteral = array_keys(array_filter(
        $sources,
        static function (string $source): bool {
            foreach (token_get_all($source) as $token) {
                if (is_array($token)
                    && $token[0] === T_CONSTANT_ENCAPSED_STRING
                    && in_array($token[1], ["'web'", '"web"'], true)) {
                    return true;
                }
            }

            return false;
        },
    ));

    $withLiteral = array_map(
        static fn (string $path): string => str_replace(str_replace('\\', '/', app_path()).'/', '', $path),
        $withLiteral,
    );

    sort($withLiteral);

    expect($withLiteral)->toBe(['Actions/Pairing/ConfirmPairing.php']);

    // And no comparison against the column anywhere, whatever literal it might use: a
    // `platform ===`, a `where('platform', ...)` or a `match ($platform)` in the send, upload,
    // reaction, watermark or typing path is the defect this file exists to make loud.
    foreach ($sources as $path => $source) {
        expect($source)->not->toMatch('/platform\s*(===|==|!==|!=)/')
            ->and($source)->not->toMatch('/where\s*\(\s*[\'"]platform[\'"]/')
            ->and($source)->not->toMatch('/match\s*\(\s*\$\w*[Pp]latform/');
    }
});

it('shares one typing bucket across the account, rather than one per platform', function () {
    $account = webParityAccount();

    $cid = $account['cid'];

    // `throttle:typing` is `Limit::perMinute(30)` keyed on `t:{user id}` -- per USER across
    // every conversation AND every device.
    foreach (range(1, 30) as $ignored) {
        test()->withToken($account['phone'])
            ->postJson("/api/v1/conversations/{$cid}/typing", ['d' => ['on' => true]])
            ->assertNoContent();
    }

    // The browser's thirty-first post against the SAME bucket. A separate limiter for web
    // devices would answer 204 here, which is precisely the "fix" that would let one account's
    // tabs post 60 a minute.
    test()->withToken($account['browser'])
        ->postJson("/api/v1/conversations/{$cid}/typing", ['d' => ['on' => true]])
        ->assertStatus(429);
});
