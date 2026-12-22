<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;

/*
 * Contact cards and static locations
 *
 * The card's one load-bearing property: it resolves to the CURRENT profile at read time — a
 * rename is reflected in every card ever sent, because no copy exists to go stale. The
 * location's: a coordinate that is not a coordinate is unwritable, held by the schema's CHECK
 * and refused by the validator as 422.
 *
 * Helpers are prefixed `card*`/`loc*` for the shared-namespace reason.
 */

/** @param array<string, mixed> $d */
function cardSend(string $token, int $cid, array $d): TestResponse
{
    return test()->withToken($token)->postJson("/api/v1/conversations/{$cid}/messages", [
        'v' => 1,
        't' => 'msg.send',
        'client_id' => (string) Str::uuid(),
        'cid' => (string) $cid,
        'd' => $d,
    ]);
}

it('sends a contact card and resolves it live, surviving a rename un-stale', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();
    ['token' => $lila, 'user' => $lilaUser] = signIn('card-lila@example.com', 'card_lila');

    $id = (int) cardSend($ravi, $cid, [
        'type' => 'contact', 'contact' => ['user_id' => $lilaUser->id],
    ])->assertCreated()->json('d.message_id');

    $row = pollMessage($asha, $cid, $id);
    expect($row['type'])->toBe('contact')
        ->and($row['contact']['user_id'])->toBe((string) $lilaUser->id)
        ->and($row['contact']['username'])->toBe('card_lila');

    // The rename. The card was sent BEFORE it; the reader sees the new name, because a card is
    // a reference and never a frozen copy.
    test()->withToken($lila)->patchJson('/api/v1/me/profile', ['display_name' => 'Lila Renamed'])
        ->assertOk();

    expect(pollMessage($asha, $cid, $id)['contact']['display_name'])->toBe('Lila Renamed');
});

it('refuses a card naming a user that does not exist', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    cardSend($ravi, $cid, ['type' => 'contact', 'contact' => ['user_id' => 999999]])
        ->assertStatus(422)
        ->assertJsonPath('error.fields', ['contact.user_id' => ['unknown']]);

    expect((int) DB::scalar('SELECT count(*) FROM message_contacts'))->toBe(0);
});

it('refuses a contact send with no payload, consuming no seq', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $before = (int) DB::scalar('SELECT last_seq FROM conversations WHERE id = ?', [$cid]);

    cardSend($ravi, $cid, ['type' => 'contact'])->assertStatus(422);

    expect((int) DB::scalar('SELECT last_seq FROM conversations WHERE id = ?', [$cid]))->toBe($before);
});

it('sends a location with a label and carries floats on the wire', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    $id = (int) cardSend($ravi, $cid, [
        'type' => 'location',
        'location' => ['lat' => 19.076, 'lng' => 72.8777, 'label' => 'Juhu Beach'],
    ])->assertCreated()->json('d.message_id');

    $row = pollMessage($asha, $cid, $id);
    expect($row['type'])->toBe('location')
        ->and($row['location']['lat'])->toBe(19.076)
        ->and($row['location']['lng'])->toBe(72.8777)
        ->and($row['location']['label'])->toBe('Juhu Beach');
});

it('accepts a location with no label, and the poles and the antimeridian', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    cardSend($ravi, $cid, ['type' => 'location', 'location' => ['lat' => -90, 'lng' => 180]])
        ->assertCreated();
    cardSend($ravi, $cid, ['type' => 'location', 'location' => ['lat' => 90, 'lng' => -180]])
        ->assertCreated();
});

it('refuses out-of-range coordinates as 422, never a 500', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    foreach ([['lat' => 90.001, 'lng' => 0], ['lat' => 0, 'lng' => -180.001], ['lat' => 'x', 'lng' => 0]] as $bad) {
        cardSend($ravi, $cid, ['type' => 'location', 'location' => $bad])->assertStatus(422);
    }

    expect((int) DB::scalar('SELECT count(*) FROM message_locations'))->toBe(0);
});

it('drops both siblings from the wire on a tombstone', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid, 'asha_id' => $ashaId] = pair();

    $card = (int) cardSend($ravi, $cid, ['type' => 'contact', 'contact' => ['user_id' => $ashaId]])
        ->json('d.message_id');
    $loc = (int) cardSend($ravi, $cid, ['type' => 'location', 'location' => ['lat' => 1, 'lng' => 2]])
        ->json('d.message_id');

    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$card}")->assertOk();
    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$loc}")->assertOk();

    expect(pollMessage($asha, $cid, $card))->not->toHaveKey('contact');
    expect(pollMessage($asha, $cid, $loc))->not->toHaveKey('location');
});

it('refuses to edit a contact or a location: they have no body', function () {
    ['ravi' => $ravi, 'cid' => $cid, 'asha_id' => $ashaId] = pair();

    $card = (int) cardSend($ravi, $cid, ['type' => 'contact', 'contact' => ['user_id' => $ashaId]])
        ->json('d.message_id');
    $loc = (int) cardSend($ravi, $cid, ['type' => 'location', 'location' => ['lat' => 1, 'lng' => 2]])
        ->json('d.message_id');

    // Voice's own treatment, extended: the edit path folds "not editable" into the same 404 a
    // stranger's message gets, and writes NOTHING — without the classify refusal,
    // BodyNormaliser would happily land an arbitrary body on a message the send path refused
    // one for, and the newest-message preview would trade its kind marker for that body.
    foreach ([$card, $loc] as $id) {
        test()->withToken($ravi)->patchJson("/api/v1/messages/{$id}", ['d' => ['body' => 'smuggled']])
            ->assertNotFound();
    }

    expect(DB::table('messages')->whereIn('id', [$card, $loc])->whereNull('body')->count())->toBe(2)
        ->and(DB::table('messages')->whereIn('id', [$card, $loc])->whereNotNull('edited_at')->count())->toBe(0);
});
