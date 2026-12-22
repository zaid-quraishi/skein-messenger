#!/usr/bin/env bash

set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/../.."

artefacts=$(find android/androidApp/build/outputs -name '*.aab' -o -name '*-release*.apk' 2>/dev/null || true)

if [ -z "$artefacts" ]; then
    printf 'no release artefact found under android/androidApp/build/outputs\n' >&2
    printf 'run ./gradlew :androidApp:assembleRelease (or bundleRelease) first\n' >&2
    exit 1
fi

status=0

for artefact in $artefacts; do
    printf 'checking %s\n' "$artefact"

    # -p writes the entry to stdout; grep -q over the whole archive catches the string
    # wherever it landed -- manifest, dex, or resources.
    if unzip -p "$artefact" '*' 2>/dev/null | grep -aq 'chat\.skein\.debug'; then
        printf '  FAIL: contains chat.skein.debug\n' >&2
        status=1
    else
        printf '  ok: no chat.skein.debug\n'
    fi
done

if [ "$status" -ne 0 ]; then
    printf '\nA release build must not carry the fault-injection receivers. They belong in\n' >&2
    printf 'androidApp/src/debug/ and in src/debug/AndroidManifest.xml only.\n' >&2
    exit 1
fi
