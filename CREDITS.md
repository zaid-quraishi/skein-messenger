# Credits

Where every brand asset in this repository came from, and on what terms. Add an entry when an
asset is first imported, not afterwards.

## The Skein mark

- **Source:** original work, made for this project.
- **How:** constructed with compass and rule: two circles of radius 120 with centres 170 either side of the canvas centre,
  joined by their internal common tangents, the second tangent cut round the first, the figure
  turned -27 degrees. The construction is written out in the SVG's header comment.
- **Terms:** owned by the project like the rest of the source. No third-party licence applies.
- **Files:** every launcher, splash, notification and store asset in `android/`.

## Stickers — `server/resources/stickers/`

Two catalog packs, vendored once from pinned upstream files, re-encoded to animated WebP, and committed. No request for either
source is ever made at runtime; see `server/resources/stickers/LICENSES/` for the full
notices that travel with the files.

- **Noto (`noto`), 48 stickers.** Noto Emoji Animation © Google,
  <https://googlefonts.github.io/noto-emoji-animation/>, licensed
  [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/), provided as is with no
  warranties. Read 2026-09-21: the site's FAQ states "Animated Noto Emoji is licensed
  under CC BY 4.0" and that ".json and 512x512 .avif, .webp, and .gif are available."
  **Modified:** re-encoded to WebP, every second frame kept, loop start moved to each
  animation's rest pose.
- **Fluent 3D (`fluent3d`), 32 stickers.** Fluent Emoji 3D (animated edition) © Microsoft
  Corporation, MIT License, <https://github.com/microsoft/fluentui-emoji-animated>,
  pinned to commit `daa0365c09795789ed2bc6e8b228c97736cb6669`. **Modified:** re-encoded to
  WebP, every second frame kept. Full licence text:
  `server/resources/stickers/LICENSES/MIT-fluentui-emoji-animated.txt`.

## The wordmark — `res/drawable/splash_wordmark.xml`

- **Source:** the word "Skein" set in Manrope ExtraBold (`res/font/manrope_800.ttf`, which the
  app already bundles), converted to outlines with fontTools.
- **Font:** Manrope by Mikhail Sharanda, SIL Open Font License 1.1. The OFL allows the font's
  outlines to be embedded as artwork; the wordmark is a rendering of text, not a modified font.

## Fonts the clients ship

Each of these also has a fixed entry on the client's own Acknowledgements page (Android:
Settings › Help › Acknowledgements; web: the Acknowledgements section of Help), beside the
sticker packs, which that page reads from the catalog.

- **Manrope — the Android interface font (`android/androidApp/src/main/res/font/manrope_*.ttf`).**
  The font's own name table reads
  "Copyright 2019 The Manrope Project Authors (https://github.com/sharanda/manrope)" and
  "SIL Open Font License, Version 1.1". Licence:
  [OFL 1.1](https://scripts.sil.org/OFL), the link the Acknowledgements page carries. Not modified.
- **Twemoji Country Flags — the web's flag font** (loaded from the
  `country-flag-emoji-polyfill` package as a same-origin asset).
  Twemoji Country Flags font, from country-flag-emoji-polyfill by TalkJS. Flag art from
  Twemoji © Twitter, Inc and other contributors, <https://github.com/twitter/twemoji>,
  licensed [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/), provided as is with
  no warranties. **Modified before it reached us:** built into a colour font by Mozilla
  (Twemoji Mozilla) and cut down to flags by TalkJS. Not modified by Skein.
- **`country-flag-emoji-polyfill` 0.1.10 — the loader for that font.**
  country-flag-emoji-polyfill © 2022 TalkJS, MIT License. Full text, from the package's
  own `LICENSE.md`:

  ```text
  Copyright (c) 2022 TalkJS

  Permission is hereby granted, free of charge, to any person obtaining a copy
  of this software and associated documentation files (the "Software"), to deal
  in the Software without restriction, including without limitation the rights
  to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
  copies of the Software, and to permit persons to whom the Software is
  furnished to do so, subject to the following conditions:

  The above copyright notice and this permission notice shall be included in all
  copies or substantial portions of the Software.

  THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
  IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
  FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
  AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
  LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
  SOFTWARE.
  ```
