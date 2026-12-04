#!/usr/bin/env bash
# Expected values come from the spec (arch-required-ci spec section 12, L1-L9),
# not from the implementation.
set -euo pipefail

cd "$(dirname "$0")/../.."
decide=.github/scripts/legacy-plan-run-guard/decide.sh
fail=0

check() {
  local id=$1 created=$2 bases=$3 want=$4 got
  got=$(CREATED_AT="$created" BASE_REFS="$bases" "$decide")
  if [[ "$got" == "$want" ]]; then
    echo "ok   $id: $got"
  else
    echo "FAIL $id: want '$want' got '$got'"
    fail=1
  fi
}

check_error() {
  local id=$1 created=$2 bases=$3
  if CREATED_AT="$created" BASE_REFS="$bases" "$decide" >/dev/null 2>&1; then
    echo "FAIL $id: expected input error"
    fail=1
  else
    echo "ok   $id: input error"
  fi
}

nl=$'\n'
check L1 2026-12-03T19:20:41Z main "cancel r28-pre-cutoff"
check L2 2026-12-04T00:24:37Z main "cancel r28-pre-cutoff"
check L3 2026-12-04T00:24:38Z main "allow"
check L4 2026-12-05T00:00:00Z main "allow"
check L5 2026-12-05T00:00:00Z boxp-978-old "cancel r27-non-main-base"
check L6 2026-12-05T00:00:00Z "main${nl}boxp-978-old" "cancel r27-non-main-base"
check L7 2026-12-05T00:00:00Z "" "cancel base-unknown"
check L8 2026-12-01T00:00:00Z boxp-978-old "cancel r28-pre-cutoff"
check_error L9a "" main
check_error L9b "2026-12-05 00:00:00" main
check_error L9c "not-a-time" main

exit "$fail"
