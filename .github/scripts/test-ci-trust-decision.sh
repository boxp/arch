#!/usr/bin/env bash
# Tests for ci-trust-decision.sh (BOXP-937, BOXP-978). The expected values come from the spec
# (Obsidian Projects/arch-required-ci-migration/spec.md, section 3, examples E1-E14),
# not from the implementation.
# Usage: .github/scripts/test-ci-trust-decision.sh
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
decide="${script_dir}/ci-trust-decision.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

failures=0
n=0

# expect NAME SAME_REPO CI_DEFINITION TERRAFORM RENOVATE BASE_MAIN PRIVILEGED GUARD HOLD [MESSAGE_PATTERN]
expect() {
  local name="$1" same="$2" cidef="$3" tf="$4" renovate="$5" base="$6"
  local want_priv="$7" want_guard="$8" want_hold="$9" want_msg="${10-}"
  local out="${work}/${name}.out" got_priv got_guard got_hold got_msg
  n=$((n + 1))
  : >"$out"
  if ! SAME_REPO="$same" CI_DEFINITION="$cidef" TERRAFORM="$tf" RENOVATE="$renovate" BASE_MAIN="$base" \
    GITHUB_OUTPUT="$out" bash "$decide" >/dev/null 2>&1; then
    echo "FAIL: ${name}: exited non-zero"
    failures=$((failures + 1))
    return
  fi
  got_priv="$(sed -n 's/^privileged=//p' "$out")"
  got_guard="$(sed -n 's/^guard=//p' "$out")"
  got_hold="$(sed -n 's/^auto_merge_hold=//p' "$out")"
  got_msg="$(sed -n 's/^guard_message=//p' "$out")"
  if [[ "$got_priv" != "$want_priv" || "$got_guard" != "$want_guard" || "$got_hold" != "$want_hold" ]]; then
    echo "FAIL: ${name}: got privileged=${got_priv} guard=${got_guard} hold=${got_hold}, want ${want_priv} ${want_guard} ${want_hold}"
    failures=$((failures + 1))
    return
  fi
  if [[ -n "$want_msg" ]] && ! grep -q -- "$want_msg" <<<"$got_msg"; then
    echo "FAIL: ${name}: guard_message '${got_msg}' does not contain '${want_msg}'"
    failures=$((failures + 1))
    return
  fi
  echo "ok: ${name}"
}

# expect_reject NAME SAME_REPO CI_DEFINITION TERRAFORM RENOVATE BASE_MAIN
expect_reject() {
  local name="$1"
  n=$((n + 1))
  if SAME_REPO="$2" CI_DEFINITION="$3" TERRAFORM="$4" RENOVATE="$5" BASE_MAIN="$6" \
    GITHUB_OUTPUT="${work}/${name}.out" bash "$decide" >/dev/null 2>&1; then
    echo "FAIL: ${name}: accepted an invalid input"
    failures=$((failures + 1))
    return
  fi
  echo "ok: ${name}"
}

#      name                        same  cidef tf    renov base  priv  guard hold  message
expect E1-same-plain true false false false true true pass false
expect E2-same-terraform true false true false true true pass false
expect E3-same-ci-definition true true false false true false pass false
expect E4-same-ci-and-terraform true true true false true false fail false "split"
expect E5-fork-plain false false false false true false pass false
expect E6-fork-terraform false false true false true false fail false "same repository"
expect E7-fork-ci-and-terraform false true true false true false fail false "same repository"
expect E8-renovate-terraform true false true true true true pass false
expect E9-renovate-ci-definition true true false true true false pass true
# BOXP-978 R27: the privileged plan runs only for PRs into main.
expect E10-non-main-terraform true false true false false false fail false "base"
expect E11-non-main-plain true false false false false false pass false
expect E12-non-main-renovate-terraform true false true true false false fail true "base"
expect E13-fork-non-main-terraform false false true false false false fail false "same repository"
expect E14-non-main-ci-and-terraform true true true false false false fail false "split"

# The remaining combinations of the 5 inputs follow the same rules (spec section 2).
for same in true false; do
  for cidef in true false; do
    for tf in true false; do
      for renov in true false; do
        for base in true false; do
          priv=false
          [[ "$same" == true && "$cidef" == false && "$base" == true ]] && priv=true
          guard=pass
          [[ "$priv" == false && "$tf" == true ]] && guard=fail
          hold=false
          [[ "$renov" == true && "$priv" == false ]] && hold=true
          expect "all-${same}-${cidef}-${tf}-${renov}-${base}" "$same" "$cidef" "$tf" "$renov" "$base" "$priv" "$guard" "$hold"
        done
      done
    done
  done
done

# Anything other than true/false is rejected (fail closed).
expect_reject reject-empty-same "" false false false true
expect_reject reject-word-cidef true yes false false true
expect_reject reject-upper-terraform true false TRUE false true
expect_reject reject-unset-renovate true false false "" true
expect_reject reject-unset-base true false true false ""
expect_reject reject-word-base true false true false main

echo "${n} cases, ${failures} failures"
[[ "$failures" -eq 0 ]]
