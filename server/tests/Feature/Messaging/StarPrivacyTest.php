<?php

declare(strict_types=1);

use App\Jobs\FanOutMessage;
use App\Models\User;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Route;
use Illuminate\Support\Str;

/**
 * Ravi (author, admin), Asha (the starrer) and Kiran (an uninvolved third participant) in one
 * group.
 *
 * A group rather than `pair()`'s DM, because "the author cannot see it" and "a third
 * participant cannot see it" are two different claims and a DM has no third participant to
 * make the second one with.
 *
 * @return array{ravi: string, asha: string, kiran: string, asha_id: int, cid: int}
 */
function starPrivacyTrio(): array
{
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');
    ['token' => $kiran] = signIn('kiran@example.com', 'kiran_p');

    $cid = (int) createGroup($ravi, ['asha', 'kiran_p'])->assertCreated()->json('conversation.id');

    return [
        'ravi' => $ravi,
        'asha' => $asha,
        'kiran' => $kiran,
        'asha_id' => (int) $ashaUser->id,
        'cid' => $cid,
    ];
}

/**
 * One row out of a `/sync` batch, by client_id.
 *
 * @return array<string, mixed>
 */
function starPrivacySyncRow(string $token, int $cid, string $clientId): array
{
    $row = collect(batchFor(sync($token, [$cid => 0]), $cid)['messages'])
        ->firstWhere('client_id', $clientId);

    expect($row)->not->toBeNull('the message was not in the sync batch, so this asserted nothing');

    return $row;
}

/**
 * The `msg.new` payload for one message, captured off the broadcaster.
 *
 * Recipient-independent by construction -- one payload, broadcast to every channel -- which is
 * precisely why a per-reader mark can never ride it.
 *
 * @return array<string, mixed>
 */
function starPrivacyMsgNew(int $messageId, int $cid): array
{
    $recorder = recordBroadcasts();

    (new FanOutMessage($messageId, $cid))->handle();

    $frame = collect($recorder->sent)->firstWhere('event', 'msg.new');

    expect($frame)->not->toBeNull('no msg.new frame was broadcast, so this asserted nothing');

    return $frame['payload']['d'];
}

/**
 * All four serialisation paths for one message, as two readers see them.
 *
 * The fourth is `GET /search`: on this product that is the only route returning a message the
 * caller neither just sent nor synchronised, so it is the history read. (The starred list is
 * deliberately NOT one of the four -- it is the one place the mark is allowed to have an
 * effect.)
 *
 * @param  array<string, mixed>  $sendBody  the original create's body, replayed
 *                                          for its dedupe hit
 * @return array<string, mixed>
 */
function starPrivacyPaths(string $author, string $third, int $cid, int $messageId, string $clientId, string $term, array $sendBody): array
{
    return [
        // The dedupe hit returns a body byte-identical to the original create's, which is what
        // makes the acknowledgement re-capturable at all.
        'ack' => test()->withToken($author)->postJson("/api/v1/conversations/{$cid}/messages", $sendBody)->json('d'),
        'msg.new' => starPrivacyMsgNew($messageId, $cid),
        'sync (author)' => starPrivacySyncRow($author, $cid, $clientId),
        'sync (third party)' => starPrivacySyncRow($third, $cid, $clientId),
        'history (author)' => collect(searchApi($author, $term)->assertOk()->json('results'))
            ->firstWhere('message.id', $messageId),
        'history (third party)' => collect(searchApi($third, $term)->assertOk()->json('results'))
            ->firstWhere('message.id', $messageId),
    ];
}

it('serialises a starred message byte-identically to an unstarred one on every path', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'kiran' => $kiran, 'cid' => $cid] = starPrivacyTrio();

    $term = 'zqs'.Str::lower(Str::random(12));
    $clientId = (string) Str::uuid();

    $sendBody = [
        'v' => 1,
        't' => 'msg.send',
        'client_id' => $clientId,
        'cid' => (string) $cid,
        'd' => ['type' => 'text', 'body' => "the plan {$term}"],
    ];

    $messageId = (int) test()->withToken($ravi)
        ->postJson("/api/v1/conversations/{$cid}/messages", $sendBody)
        ->assertStatus(201)
        ->json('d.message_id');

    $before = starPrivacyPaths($ravi, $kiran, $cid, $messageId, $clientId, $term, $sendBody);

    foreach ($before as $path => $payload) {
        expect($payload)->not->toBeNull("the {$path} path produced nothing, so this asserted nothing");
    }

    // Asha stars it. Ravi wrote it; Kiran is in the room. Neither may notice.
    star($asha, $messageId)->assertNoContent();

    expect(DB::table('message_stars')->where('message_id', $messageId)->count())->toBe(1);

    $after = starPrivacyPaths($ravi, $kiran, $cid, $messageId, $clientId, $term, $sendBody);

    foreach ($before as $path => $payload) {
        // Encoded, not `toEqual`: an added key, a reordered one and a null-valued one all
        // survive a loose comparison and none survives this.
        expect(json_encode($after[$path]))->toBe(json_encode($payload), "the {$path} path changed when the message was starred");
    }

    // And the same again once it is unstarred, because "it was starred once" is as private as
    // "it is starred now".
    unstar($asha, $messageId)->assertNoContent();

    foreach (starPrivacyPaths($ravi, $kiran, $cid, $messageId, $clientId, $term, $sendBody) as $path => $payload) {
        expect(json_encode($payload))->toBe(json_encode($before[$path]), "the {$path} path changed when the message was unstarred");
    }
});

/*
 * The word itself does not appear. A weaker restatement of the test above, and it earns its
 * place by catching the shape the byte comparison cannot: a key added to a path this file
 * forgot to capture.
 */
it('never emits the word star on any message-carrying path', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'kiran' => $kiran, 'cid' => $cid] = starPrivacyTrio();

    $term = 'zqs'.Str::lower(Str::random(12));
    $clientId = (string) Str::uuid();

    $messageId = (int) send($ravi, $cid, "budget {$term}", $clientId)->assertStatus(201)->json('d.message_id');

    star($asha, $messageId)->assertNoContent();
    star($ravi, $messageId)->assertNoContent();

    $payloads = [
        'msg.new' => starPrivacyMsgNew($messageId, $cid),
        'sync (author)' => starPrivacySyncRow($ravi, $cid, $clientId),
        'sync (third party)' => starPrivacySyncRow($kiran, $cid, $clientId),
        'history (third party)' => searchApi($kiran, $term)->assertOk()->json(),
        'conversation delta' => delta($kiran),
        'participants' => test()->withToken($kiran)
            ->getJson("/api/v1/conversations/{$cid}/participants")->assertOk()->json(),
    ];

    foreach ($payloads as $path => $payload) {
        expect(Str::contains(Str::lower((string) json_encode($payload)), 'star'))
            ->toBeFalse("the {$path} payload mentioned a star");
    }
});

/*
 * There is no route through which another user's stars, or a count of them, could be asked for
 * -- held against the ROUTE LIST rather than against this file's imagination, so a fourth star
 * route added anywhere fails here.
 */
it('registers exactly three star routes and none that names a user', function () {
    // A whole path SEGMENT of `star` or `starred`, not the substring: `/auth/start` contains
    // one and is not a star route.
    $starRoutes = collect(Route::getRoutes()->getRoutes())
        ->map(fn ($route): string => strtoupper(implode('|', array_diff($route->methods(), ['HEAD']))).' /'.$route->uri())
        ->filter(fn (string $signature): bool => preg_match('#(^|/)star(red)?($|/)#i', $signature) === 1)
        ->values()
        ->sort()
        ->values()
        ->all();

    expect($starRoutes)->toBe([
        'DELETE /api/v1/messages/{id}/star',
        'GET /api/v1/starred',
        'PUT /api/v1/messages/{id}/star',
    ]);
});

it('returns nothing another user starred', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'kiran' => $kiran, 'cid' => $cid] = starPrivacyTrio();

    $mine = (int) send($ravi, $cid, 'mine')->json('d.message_id');
    $hers = (int) send($ravi, $cid, 'hers')->json('d.message_id');

    star($ravi, $mine)->assertNoContent();
    star($asha, $hers)->assertNoContent();

    expect(starredIds($ravi))->toBe([$mine]);
    expect(starredIds($asha))->toBe([$hers]);
    expect(starredIds($kiran))->toBe([]);
});

/*
 * A star OUTLIVES membership, and stops resolving the moment membership ends.
 *
 * Leaving is not a deletion: the row survives untouched, and the participants join in
 * `ListStarred` is what stops it returning the message -- with no cleanup job, no sweep and no
 * window. The proof that it is the join and not a deletion is that rejoining brings the entry
 * back, which no cleanup could.
 */
it('stops resolving a star when its owner leaves, without touching the row', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'asha_id' => $ashaId, 'cid' => $cid] = starPrivacyTrio();

    $id = (int) send($ravi, $cid, 'the thing we agreed')->json('d.message_id');

    star($asha, $id)->assertNoContent();

    expect(starredIds($asha))->toBe([$id]);

    $row = (array) DB::table('message_stars')
        ->where('message_id', $id)->where('user_id', $ashaId)->first();

    test()->withToken($asha)
        ->deleteJson("/api/v1/conversations/{$cid}/participants/me")
        ->assertNoContent();

    expect(starredIds($asha))->toBe([]);

    // The row is exactly as it was -- same created_at, not tombstoned, not moved.
    expect((array) DB::table('message_stars')
        ->where('message_id', $id)->where('user_id', $ashaId)->first())->toEqual($row);

    // And it is the JOIN, not a deletion: rejoining restores the entry.
    test()->withToken($ravi)
        ->postJson("/api/v1/conversations/{$cid}/participants", [
            'username' => User::query()->findOrFail($ashaId)->username,
        ])
        ->assertSuccessful();

    expect(starredIds($asha))->toBe([$id]);
});
