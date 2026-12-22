<?php

declare(strict_types=1);

use App\Exceptions\ApiException;
use App\Support\EmojiNormaliser;

/*
 * App\Support\EmojiNormaliser
 *
 * Called directly rather than through the endpoint, which does not exist yet.
 */

function normaliseEmoji(mixed $value): string
{
    return EmojiNormaliser::normalise($value);
}

/** @return array{code: string, fields: array<string, mixed>} */
function emojiRejectionOf(mixed $value): array
{
    try {
        EmojiNormaliser::normalise($value);
    } catch (ApiException $e) {
        return ['code' => $e->errorCode->value, 'fields' => $e->fields];
    }

    throw new RuntimeException('expected a rejection, got an accepted value');
}

/*
 * Admitted: everything a real keyboard produces
 *
 * ZWJ, both variation selectors, the skin-tone modifiers and the tag characters are all legal
 * inside an emoji sequence.
 */

it('admits the sequences real keyboards produce', function (string $emoji) {
    expect(normaliseEmoji($emoji))->toBe($emoji);
})->with([
    'bare thumbs up' => ["\u{1F44D}"],
    'thumbs up with VS-16' => ["\u{1F44D}\u{FE0F}"],
    'heart with VS-15 (text presentation)' => ["\u{2764}\u{FE0E}"],
    'skin-tone modifier' => ["\u{1F44D}\u{1F3FF}"],
    'ZWJ couple' => ["\u{1F468}\u{200D}\u{1F469}"],
    // Spelled out rather than shared with ReactionSchemaTest: a constant declared at a test
    // file's scope is only visible to files loaded into the same process AFTER it, which is a
    // load-order dependency in a serial run and a coin toss under --parallel.
    'four-person family with skin tones' => ["\u{1F468}\u{1F3FB}\u{200D}\u{1F469}\u{1F3FD}\u{200D}\u{1F467}\u{1F3FF}\u{200D}\u{1F466}\u{1F3FC}"],
    'tag-character subdivision flag' => ["\u{1F3F4}\u{E0067}\u{E0062}\u{E0073}\u{E0063}\u{E0074}\u{E007F}"],
    'not in the quick set at all' => ["\u{1F389}"],
]);

it('accepts a value of exactly 64 bytes and refuses one of 65', function () {
    $atTheCeiling = str_repeat('👍', 16);

    expect(strlen($atTheCeiling))->toBe(64);
    expect(normaliseEmoji($atTheCeiling))->toBe($atTheCeiling);

    // Never truncated. A silently shortened reaction is a worse outcome than a refused one,
    // because the sender believes it landed.
    expect(emojiRejectionOf($atTheCeiling.'a')['fields'])->toBe(['emoji' => ['too_long']]);
});

/*
 * Refused: the class that damages a renderer
 *
 * Not "is this an emoji" -- the server has no opinion about that, and holds no allowlist. What
 * it refuses is a newline or a tab breaking a chip row's layout, a bidi override reversing the
 * text around it, a line or paragraph separator, and a run of zero-width characters posing as
 * a chip.
 */

it('refuses controls, bidi overrides and separators', function (string $emoji) {
    expect(emojiRejectionOf($emoji))->toBe([
        'code' => 'validation_failed',
        'fields' => ['emoji' => ['control_characters']],
    ]);
})->with([
    'NUL' => ["\u{1F44D}\u{0000}"],
    'tab' => ["\u{1F44D}\t"],
    'line feed' => ["\u{1F44D}\n"],
    'carriage return' => ["\u{1F44D}\r"],
    'C1 control' => ["\u{1F44D}\u{0085}"],
    'DEL' => ["\u{1F44D}\u{007F}"],
    'right-to-left override' => ["\u{1F44D}\u{202E}"],
    'left-to-right override' => ["\u{1F44D}\u{202D}"],
    'right-to-left isolate' => ["\u{1F44D}\u{2067}"],
    'right-to-left mark' => ["\u{1F44D}\u{200F}"],
    'arabic letter mark' => ["\u{1F44D}\u{061C}"],
    'zero-width space' => ["\u{1F44D}\u{200B}"],
    'zero-width non-joiner' => ["\u{1F44D}\u{200C}"],
    'byte order mark' => ["\u{1F44D}\u{FEFF}"],
    'line separator' => ["\u{1F44D}\u{2028}"],
    'paragraph separator' => ["\u{1F44D}\u{2029}"],
    'word joiner' => ["\u{1F44D}\u{2060}"],
]);

it('refuses anything that renders as nothing', function (mixed $value, string $rule) {
    expect(emojiRejectionOf($value)['fields'])->toBe(['emoji' => [$rule]]);
})->with([
    'empty string' => ['', 'empty'],
    'spaces' => ['   ', 'empty'],
    'no-break space' => ["\u{00A0}", 'empty'],
    // A lone joiner survives the character class (ZWJ is carved out) and dies here instead,
    // which is the right outcome: it renders as nothing.
    'a lone ZWJ' => ["\u{200D}", 'empty'],
    'not a string' => [null, 'required'],
    'a number' => [7, 'required'],
    'malformed UTF-8' => ["\xC3\x28", 'encoding'],
]);

it('normalises to NFC so two encodings of one emoji become one stored value', function () {
    // U+2764 U+FE0F is already NFC; the composition case that actually moves is a base plus a
    // combining mark, which is the property BodyNormaliser::nfc() is being borrowed for.
    $decomposed = "\u{0041}\u{030A}";                 // A + COMBINING RING ABOVE
    $composed = "\u{00C5}";                           // ANGSTROM-shaped A-with-ring

    expect(normaliseEmoji($decomposed))->toBe($composed)
        ->and(normaliseEmoji($composed))->toBe($composed);
});

it('holds no allowlist, so the picker can widen with no server change', function () {
    // The six the first client ships, plus one it does not. All seven are the same to the
    // server -- which is the entire reversibility claim ("storage is TEXT so any-emoji later
    // is a UI-only change") made checkable.
    foreach (['👍', '❤️', '😂', '😮', '😢', '🙏', '🎉'] as $emoji) {
        expect(normaliseEmoji($emoji))->toBe($emoji);
    }
});
