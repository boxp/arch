#!/usr/bin/env bash
# BOXP-1014: checks docker/codex-workspace/even-terminal-log-redact.sh against
# the examples in the spec (vault Projects/codex-workspace-even-terminal-log-redaction/spec.md)
# and against the real start banners of even-terminal 0.10.5 and 0.20.1 (fixtures, fake token).
set -euo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd)"
filter="${EVEN_TERMINAL_LOG_REDACT:-${root}/docker/codex-workspace/even-terminal-log-redact.sh}"
fixture_token="deadbeefcafebabe0123456789abcdef0011223344556677"
failures=0

check() {
  local name="$1" input="$2" expected="$3" actual
  actual="$(printf '%s\n' "${input}" | "${filter}" 2>&1)" || actual="<filter failed: $?>"
  if [[ "${actual}" == "${expected}" ]]; then
    echo "ok: ${name}"
  else
    echo "FAIL: ${name}: expected [${expected}] got [${actual}]"
    failures=$((failures + 1))
  fi
}

check "full token line" "  Full token: s3cr3tvalue" "  Full token: <redacted>"
check "short token line with padding" "  ██  ████████     Token  :  abcd1234...wxyz" "  ██  ████████     Token: <redacted>"
check "token query parameter" "http://203.0.113.5:3456?token=s3cr3t&defaultProvider=codex" "http://203.0.113.5:3456?token=<redacted>&defaultProvider=codex"
check "token query parameter at end" "GET /api?name=x&token=s3cr3t" "GET /api?name=x&token=<redacted>"
check "upper case key" "ACCESS_TOKEN: s3cr3t" "ACCESS_TOKEN: <redacted>"
check "bearer value" "Authorization: Bearer s3cr3t" "Authorization: Bearer <redacted>"
check "QR line" "    █▀▀▀▀▀█ ▄▄ █▀▀▀▀▀█" "<even-terminal QR code redacted>"
check "coloured QR line" $'\033[40m\033[37m▀▀▀ ▄▄█\033[0m' "<even-terminal QR code redacted>"
check "logo line with text is kept" "  ██  ████████     Even Terminal v0.10.5" "  ██  ████████     Even Terminal v0.10.5"
check "ordinary line is kept" "[server] listening on 3456" "[server] listening on 3456"
check "empty line is kept" "" ""
check "already redacted http log is kept" "GET /?token=REDACTED 200" "GET /?token=<redacted> 200"

# Real start banners (fake token): 0.10.5 printServerBanner and, since
# BOXP-1071, 0.20.1 formatBanner + formatPairing.
for version in 0.10.5 0.20.1; do
  fixture="${root}/tests/codex-workspace/fixtures/even-terminal-${version}-banner.txt"
  if [[ ! -s "${fixture}" ]] || ! grep -q "${fixture_token}" "${fixture}"; then
    echo "FAIL: ${version} fixture missing or without the fake token"
    failures=$((failures + 1))
    continue
  fi
  out="$("${filter}" <"${fixture}")" || out=""
  if grep -q "${fixture_token}" <<<"${out}" || grep -q "${fixture_token:0:8}" <<<"${out}" || grep -q "${fixture_token: -4}" <<<"${out}"; then
    echo "FAIL: ${version} banner: token (or its first 8 / last 4 characters) still present"
    failures=$((failures + 1))
  else
    echo "ok: ${version} banner hides the full, shortened and URL token"
  fi
  if LC_ALL=C grep -qE '^[[:space:]]*(▀|▄|█)((▀|▄|█)|[[:space:]])*$' <<<"${out}"; then
    echo "FAIL: ${version} banner: a QR-only line is still present"
    failures=$((failures + 1))
  else
    echo "ok: ${version} banner has no QR-only line"
  fi
  if ! grep -q "Even Terminal v${version}" <<<"${out}"; then
    echo "FAIL: ${version} banner: version line lost"
    failures=$((failures + 1))
  else
    echo "ok: ${version} banner keeps the version line"
  fi
done

if ((failures > 0)); then
  echo "${failures} check(s) failed"
  exit 1
fi
echo "all checks passed"
