<?php

declare(strict_types=1);

use App\Support\Text;

it('refuses exactly the code points the original literal refused', function () {
    $literal = '/[\p{Cc}\x{2028}\x{2029}\x{200B}-\x{200F}\x{202A}-\x{202E}\x{2060}-\x{2064}\x{2066}-\x{2069}\x{FEFF}]/u';

    $points = [...range(0x0000, 0xD7FF), ...range(0xE000, 0xFFFF), 0x10000, 0x1F600, 0xE0001, 0x10FFFF];
    $differ = [];

    foreach ($points as $point) {
        $char = mb_chr($point, 'UTF-8');

        if ((preg_match($literal, $char) === 1) !== (preg_match(Text::FORBIDDEN, $char) === 1)) {
            $differ[] = sprintf('U+%04X', $point);
        }
    }

    expect($differ)->toBe([]);
});

it('names the bidi controls D-URL-BIDI lists, and nothing else', function () {
    $matched = array_values(array_filter(
        range(0x2000, 0x206F),
        fn (int $point) => preg_match('/['.Text::BIDI.']/u', mb_chr($point, 'UTF-8')) === 1,
    ));

    expect(array_map(fn (int $point) => sprintf('U+%04X', $point), $matched))->toBe([
        'U+200E', 'U+200F',
        'U+202A', 'U+202B', 'U+202C', 'U+202D', 'U+202E',
        'U+2066', 'U+2067', 'U+2068', 'U+2069',
    ]);
});
