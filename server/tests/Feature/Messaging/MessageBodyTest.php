<?php

declare(strict_types=1);

use App\Support\BodyNormaliser;
use App\Support\Preview;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

function sendRaw(string $token, int $cid, mixed $body)
{
    return test()->withToken($token)->postJson("/api/v1/conversations/{$cid}/messages", [
        'client_id' => (string) Str::uuid(),
        'd' => ['body' => $body],
    ]);
}

it('rejects an unusable body permanently, consuming no seq', function (mixed $body) {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    sendRaw($ravi, $cid, $body)
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed')
        ->assertJsonStructure(['error' => ['fields' => ['body']]]);

    expect((int) DB::table('conversations')->find($cid)->last_seq)->toBe(0)
        ->and(DB::table('messages')->count())->toBe(0);
})->with([
    'empty' => [''],
    'spaces' => ['   '],
    'tabs and breaks' => ["\t\n  \n\t"],
    'zero width space' => ["\u{200B}\u{200B}"],
    'zero width joiner' => ["\u{200D}"],
    'null character' => ["hey\0there"],
    'missing' => [null],
    'over length' => [null],
]);

it('rejects an over-length body without truncating and accepts one at the ceiling', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    sendRaw($ravi, $cid, str_repeat('a', 4097))
        ->assertStatus(422)
        ->assertJsonPath('error.code', 'validation_failed');

    expect(DB::table('messages')->count())->toBe(0);

    $exact = str_repeat('a', 4096);
    $id = sendRaw($ravi, $cid, $exact)->assertStatus(201)->json('d.message_id');

    expect(mb_strlen(DB::table('messages')->find($id)->body))->toBe(4096);
});

it('trims the edges, preserves the interior, and normalises line endings', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $submitted = "\n\n  first line\r\n\r\n  indented   double  spaces\n\nlast\n\n  ";
    $expected = "first line\n\n  indented   double  spaces\n\nlast";

    $id = sendRaw($ravi, $cid, $submitted)->assertStatus(201)->json('d.message_id');

    expect(DB::table('messages')->find($id)->body)->toBe($expected);
});

it('strips C0 controls other than tab and line feed, then validates what remains', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = sendRaw($ravi, $cid, "a\x01b\x07c\td\ne")->assertStatus(201)->json('d.message_id');

    expect(DB::table('messages')->find($id)->body)->toBe("abc\td\ne");

    sendRaw($ravi, $cid, "\x01\x02\x03")->assertStatus(422);
});

it('normalises to NFC before the length check, so equivalent forms store identically', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $precomposed = "e\u{0301}clair";          // e + combining acute
    $composed = "\u{00E9}clair";              // precomposed é

    $a = sendRaw($ravi, $cid, $precomposed)->assertStatus(201)->json('d.message_id');
    $b = sendRaw($ravi, $cid, $composed)->assertStatus(201)->json('d.message_id');

    $bodyA = DB::table('messages')->find($a)->body;
    $bodyB = DB::table('messages')->find($b)->body;

    expect($bodyA)->toBe($bodyB)->and(mb_strlen($bodyA))->toBe(6);

    // 4096 decomposed pairs normalise to 4096 code points and are accepted.
    sendRaw($ravi, $cid, str_repeat("e\u{0301}", 4096))->assertStatus(201);
});

it('preserves emoji, joined sequences, combining marks and bidirectional text', function (string $body) {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $id = sendRaw($ravi, $cid, $body)->assertStatus(201)->json('d.message_id');

    expect(DB::table('messages')->find($id)->body)
        ->toBe(Normalizer::normalize($body, Normalizer::FORM_C));
})->with([
    'emoji' => ['Hello 😀'],
    'joined family' => ["\u{1F468}\u{200D}\u{1F469}\u{200D}\u{1F467}"],
    'skin tone' => ["\u{1F44B}\u{1F3FD}"],
    'rtl' => ['مرحبا بالعالم'],
    'astral' => ['𝔘𝔫𝔦𝔠𝔬𝔡𝔢'],
    'combining' => ["a\u{0301}\u{0302}\u{0303}"],
]);

it('builds a preview that collapses line breaks and cuts on a code point boundary', function () {
    expect(Preview::of("one\ntwo\n\nthree"))->toBe('one two three');

    $emoji = str_repeat('😀', 200);
    $preview = Preview::of($emoji);

    expect(mb_strlen($preview))->toBe(120)
        // A cut in the middle of a surrogate pair would corrupt the string.
        ->and(mb_check_encoding($preview, 'UTF-8'))->toBeTrue();
});

it('reserves the marker namespace by making U+0001 unreachable from a body', function () {
    expect(BodyNormaliser::normalise("hey\u{0001}deleted"))->toBe('heydeleted')
        ->and(Preview::DELETED)->toStartWith("\u{0001}")
        ->and(Preview::VOICE)->toStartWith("\u{0001}");
});
