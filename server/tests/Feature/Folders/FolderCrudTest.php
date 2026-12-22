<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Testing\TestResponse;

function folderCreate(string $token, mixed $name = 'Work'): TestResponse
{
    return test()->withToken($token)->postJson('/api/v1/folders', ['name' => $name]);
}

function folderRename(string $token, int $id, mixed $name): TestResponse
{
    return test()->withToken($token)->patchJson("/api/v1/folders/{$id}", ['name' => $name]);
}

/** @param  list<int>  $order */
function folderReorder(string $token, array $order): TestResponse
{
    return test()->withToken($token)->patchJson('/api/v1/folders', ['order' => $order]);
}

/** @return array<int, int> folder id => position, straight from the store */
function folderPositions(int $userId): array
{
    return DB::table('folders')->where('user_id', $userId)->orderBy('id')
        ->pluck('position', 'id')->map(fn ($p) => (int) $p)->all();
}

it('creates a folder whose id is usable for filing with no further request', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $created = folderCreate($ravi, 'Work')->assertCreated()->json();

    expect($created)->toHaveKeys(['id', 'name', 'position'])
        ->and($created['name'])->toBe('Work')
        ->and($created['position'])->toBe(1);

    // The whole point of returning the id: the very next request files into it.
    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/folder", ['folder_id' => $created['id']])
        ->assertNoContent();

    expect((int) DB::table('participants')
        ->where(['conversation_id' => $cid, 'user_id' => $raviId])->value('folder_id'))
        ->toBe($created['id']);
});

it('lands each new folder at the next position and admits duplicate names', function () {
    ['token' => $ravi] = signIn();

    expect(folderCreate($ravi, 'Work')->json('position'))->toBe(1)
        ->and(folderCreate($ravi, 'Family')->json('position'))->toBe(2);

    // Two folders called "Work": the identifier is the identity, and a 409 on the second would
    // be a refusal the user cannot act on without inventing a name they did not want.
    $duplicate = folderCreate($ravi, 'Work')->assertCreated()->json();

    expect($duplicate['name'])->toBe('Work')
        ->and($duplicate['position'])->toBe(3)
        ->and(DB::table('folders')->where('name', 'Work')->count())->toBe(2);
});

it('refuses a name DisplayNames refuses and creates nothing', function (string $name) {
    ['token' => $ravi] = signIn();

    folderCreate($ravi, $name)
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');

    expect(DB::table('folders')->count())->toBe(0);
})->with([
    'empty' => '',
    'whitespace only' => '   ',
    'over fifty code points' => [str_repeat('a', 51)],
    'C0 control' => "Work\x01shop",
    'line separator U+2028' => "Work\u{2028}shop",
    'zero width U+200B' => "Work\u{200B}shop",
    'bidi override U+202E' => "Work\u{202E}shop",
]);

it('refuses the twenty-first folder with name too_many', function () {
    ['token' => $ravi] = signIn();

    for ($i = 1; $i <= 20; $i++) {
        folderCreate($ravi, "Folder {$i}")->assertCreated();
    }

    folderCreate($ravi, 'One too many')
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonPath('error.fields.name', ['too_many']);

    expect(DB::table('folders')->count())->toBe(20)
        ->and((int) config('skein.folders.max'))->toBe(20);
});

it('answers 404 for a rename or a delete of a folder another user owns', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $hers = folderCreate($asha, 'Hers')->json('id');

    // "No such folder" and "not yours" are one answer.
    folderRename($ravi, $hers, 'Mine now')->assertNotFound();
    test()->withToken($ravi)->deleteJson("/api/v1/folders/{$hers}")->assertNotFound();

    // Also unknown ids, identically.
    folderRename($ravi, 999_999, 'Mine')->assertNotFound();

    $row = DB::table('folders')->where('id', $hers)->first();

    expect($row)->not->toBeNull()
        ->and($row->name)->toBe('Hers')
        ->and((int) $row->user_id)->toBe((int) $ashaUser->id);
});

it('renames and deletes the caller own folder', function () {
    ['token' => $ravi] = signIn();

    $id = folderCreate($ravi, 'Work')->json('id');

    expect(folderRename($ravi, $id, 'Work stuff')->assertOk()->json())
        ->toBe(['id' => $id, 'name' => 'Work stuff', 'position' => 1]);

    folderRename($ravi, $id, "bad\u{202E}")->assertStatus(422);
    expect(DB::table('folders')->where('id', $id)->value('name'))->toBe('Work stuff');

    test()->withToken($ravi)->deleteJson("/api/v1/folders/{$id}")->assertNoContent();
    expect(DB::table('folders')->count())->toBe(0);
});

it('reorders five folders in one request to exactly the requested order', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn();

    $ids = [];

    for ($i = 1; $i <= 5; $i++) {
        $ids[] = folderCreate($ravi, "F{$i}")->json('id');
    }

    // Fifth dragged to the front, the rest following.
    $desired = [$ids[4], $ids[0], $ids[1], $ids[2], $ids[3]];

    $payload = folderReorder($ravi, $desired)->assertOk()->json('folders');

    expect(array_column($payload, 'id'))->toBe($desired)
        ->and(array_column($payload, 'position'))->toBe([1, 2, 3, 4, 5]);

    // And the stored order agrees, read straight from the table.
    expect(DB::table('folders')->where('user_id', $raviUser->id)
        ->orderBy('position')->orderBy('id')->pluck('id')->map(fn ($id) => (int) $id)->all())
        ->toBe($desired);
});

it('ignores a foreign id in a reorder with a 200 and leaves that row untouched', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    ['token' => $asha, 'user' => $ashaUser] = signIn('asha@example.com', 'asha');

    $mine = folderCreate($ravi, 'Mine')->json('id');
    $hers = folderCreate($asha, 'Hers')->json('id');

    $before = folderPositions((int) $ashaUser->id);

    // A 200 rather than a 404: refusing would require counting matched rows against the
    // array's length, which discloses that the id exists.
    $payload = folderReorder($ravi, [$hers, $mine])->assertOk()->json('folders');

    expect(array_column($payload, 'id'))->toBe([$mine])
        ->and(folderPositions((int) $ashaUser->id))->toBe($before);
});

it('accepts a partial order and leaves the unnamed folders where they were', function () {
    ['token' => $ravi, 'user' => $raviUser] = signIn();

    $ids = [];

    for ($i = 1; $i <= 4; $i++) {
        $ids[] = folderCreate($ravi, "F{$i}")->json('id');
    }

    // Names only two of the four -- the case a folder created on another device between the
    // client's read and its PATCH produces.
    folderReorder($ravi, [$ids[3], $ids[2]])->assertOk();

    $positions = folderPositions((int) $raviUser->id);

    expect($positions[$ids[3]])->toBe(1)
        ->and($positions[$ids[2]])->toBe(2)
        // Untouched, and still ordered against each other by `(position, id)`.
        ->and($positions[$ids[0]])->toBe(1)
        ->and($positions[$ids[1]])->toBe(2);

    // An empty order is legal and changes nothing.
    folderReorder($ravi, [])->assertOk();
    expect(folderPositions((int) $raviUser->id))->toBe($positions);
});
