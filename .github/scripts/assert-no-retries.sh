#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/../.."

fail=0
report() {
    printf 'FORBIDDEN: %s\n%s\n' "$1" "$2"
    fail=1
}

hits=$(grep -rn -- '->flaky(\|--flaky' server/tests server/phpunit.xml || true)
[ -z "$hits" ] || report "Pest flaky reruns an unstable test up to three times" "$hits"

hits=$(grep -rnE 'continue-on-error|uses:[[:space:]]*[^[:space:]]*retry' .github/workflows || true)
[ -z "$hits" ] || report "a retried or ignored step turns a failure into a pass" "$hits"

exit "$fail"
