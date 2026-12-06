#!/usr/bin/env bash
# BOXP-1071: checks docker/codex-workspace/even-terminal-config.sh against the
# examples in the spec (vault Projects/codex-workspace-even-terminal-config/spec.md).
# The expected files come from the spec table, not from the script.
set -euo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd)"
script="${EVEN_TERMINAL_CONFIG:-${root}/docker/codex-workspace/even-terminal-config.sh}"
work="$(mktemp -d)"
trap 'rm -rf "${work}"' EXIT
failures=0
case_no=0

old_token="old-token-fedcba9876543210"
legacy="{\"version\":1,\"token\":\" ${old_token} \",\"provider\":\"codex\",\"cwd\":\"/home/boxp\",\"network\":{\"mode\":\"interface\",\"name\":\"eth0\"},\"port\":3456}"
expected_v2='{"cwd":"/home/boxp","network":{"mode":"interface","name":"eth0"},"port":3456,"provider":"codex","version":2}'

fail() {
  echo "FAIL: $1"
  failures=$((failures + 1))
}

# setup <legacy config.json or ""> [<config.v2.json>] [<config.v2.json.token>] -> sets dir
setup() {
  case_no=$((case_no + 1))
  dir="${work}/c${case_no}"
  mkdir -m 0700 "${dir}"
  if [[ -n "$1" ]]; then printf '%s\n' "$1" >"${dir}/config.json"; fi
  if [[ -n "${2:-}" ]]; then printf '%s\n' "$2" >"${dir}/config.v2.json"; fi
  if [[ -n "${3:-}" ]]; then printf '%s\n' "$3" >"${dir}/config.v2.json.token"; fi
  legacy_before="$(cat "${dir}/config.json" 2>/dev/null || echo "<none>")"
}

# run <1 when a token comes from the environment, else 0> -> sets out
run() {
  out="$(EVEN_TERMINAL_TOKEN_GIVEN="$1" "${script}" "${dir}" codex /home/boxp eth0 3456 2>&1)" ||
    fail "case ${case_no}: script exited $?: ${out}"
  if grep -qF -e "${old_token}" <<<"${out}"; then
    fail "case ${case_no}: a token value was printed"
  fi
  [[ "$(cat "${dir}/config.json" 2>/dev/null || echo "<none>")" == "${legacy_before}" ]] ||
    fail "case ${case_no}: legacy config.json changed"
  [[ ! -e "${dir}/config.json.v1.bak" && ! -e "${dir}/token" ]] ||
    fail "case ${case_no}: config.json.v1.bak or token was created"
  if compgen -G "${dir}/.even-terminal-config.*" >/dev/null; then
    fail "case ${case_no}: a temporary file was left behind"
  fi
}

assert_fresh_v2() {
  local v2="${dir}/config.v2.json"
  [[ "$(jq -cS . "${v2}" 2>/dev/null)" == "${expected_v2}" ]] || fail "$1: config.v2.json is $(cat "${v2}" 2>/dev/null)"
  [[ "$(stat -c '%a' "${v2}" 2>/dev/null)" == "600" ]] || fail "$1: config.v2.json mode is not 600"
}

assert_no_token_file() {
  [[ ! -e "${dir}/config.v2.json.token" ]] || fail "$1: config.v2.json.token exists"
}

setup ""
run 1
assert_fresh_v2 "nothing+env"
assert_no_token_file "nothing+env"
echo "ok: nothing + env token"

setup ""
run 0
assert_fresh_v2 "nothing+noenv"
assert_no_token_file "nothing+noenv"
echo "ok: nothing + no env token"

setup "${legacy}"
run 1
assert_fresh_v2 "legacy+env"
assert_no_token_file "legacy+env"
if grep -rqF "${old_token}" --exclude=config.json "${dir}"; then fail "legacy+env: old token copied"; fi
echo "ok: legacy v1 + env token leaves the legacy file alone and copies nothing"

setup "${legacy}"
run 0
assert_fresh_v2 "legacy+noenv"
if [[ -f "${dir}/config.v2.json.token" ]]; then
  [[ "$(cat "${dir}/config.v2.json.token")" == "${old_token}" ]] || fail "legacy+noenv: token file is not the trimmed old token"
  [[ "$(stat -c '%a' "${dir}/config.v2.json.token")" == "600" ]] || fail "legacy+noenv: token file mode is not 600"
else
  fail "legacy+noenv: config.v2.json.token missing"
fi
echo "ok: legacy v1 + no env token copies the old token to config.v2.json.token"

setup "${legacy}" "" "keep"
run 0
[[ "$(cat "${dir}/config.v2.json.token")" == "keep" ]] || fail "legacy+noenv+tokenfile: existing token file replaced"
assert_fresh_v2 "legacy+noenv+tokenfile"
echo "ok: an existing config.v2.json.token is kept"

setup "" '{"version":2,"port":4000}'
run 1
[[ "$(jq -cS . "${dir}/config.v2.json")" == '{"port":4000,"version":2}' ]] || fail "v2: config.v2.json changed"
assert_no_token_file "v2"
echo "ok: an existing config.v2.json is untouched"

setup '{not json'
run 0
assert_fresh_v2 "broken-legacy"
assert_no_token_file "broken-legacy"
echo "ok: a broken legacy config is ignored"

if ((failures > 0)); then
  echo "${failures} check(s) failed"
  exit 1
fi
echo "all checks passed"
