import { polyfillCountryFlagEmojis } from "country-flag-emoji-polyfill";
// The `?url` suffix, not a bare import: Vite then emits the font as a hashed, same-origin
// asset under `assets/` rather than trying to bundle a binary `.woff2` as a module, and
// nothing binary is copied into `web/public/` — the pinned npm version is the one source of
// the font.
import flagFontUrl from "country-flag-emoji-polyfill/dist/TwemojiCountryFlags.woff2?url";

/**
 * Windows draws no flag glyphs at all: 🇮🇳 shows as the letters "IN", because the two
 * regional-indicator code points have no flag glyph in any font Windows ships. The fix is a
 * font whose `unicode-range` covers flags only, loaded only into a browser that needs it.
 *
 * `polyfillCountryFlagEmojis` (from `country-flag-emoji-polyfill`, MIT) does the test: it draws
 * an ordinary emoji and a flag emoji onto a 1×1 canvas and compares the pixels, so a browser
 * that already draws flags (macOS, Android, iOS, and Chromium once it ships its own flag font)
 * injects nothing. Only a browser that fails the test gets the `<style>` element with the
 * `@font-face` this call names.
 */
export function installFlagFontPolyfill(): void {
	polyfillCountryFlagEmojis(undefined, flagFontUrl);
}
