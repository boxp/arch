#!/usr/bin/env bash
# Tests the masking of Cloudflare tunnel connection details in the public PR plan (BOXP-1014).
# Requirement: the connector source IP (origin_ip) and connection time (opened_at) of a tunnel
# must not appear in the plan log or the plan PR comment; other plan lines stay readable.
# The fixtures use documentation addresses (RFC 5737), not real values.
# Usage: .github/scripts/test-mask-tunnel-connections.sh [path/to/wc-plan-private.yaml]
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
workflow="${1:-${script_dir}/../workflows/wc-plan-private.yaml}"
script="${script_dir}/mask-tunnel-connections.sh"
failures=0

expect() {
  local label="$1" want="$2" got="$3"
  if [[ "$want" == "$got" ]]; then
    echo "ok: ${label}"
  else
    echo "FAIL: ${label}"
    echo "  want: $(printf '%q' "$want")"
    echo "  got:  $(printf '%q' "$got")"
    failures=$((failures + 1))
  fi
}

# M1: every distinct origin_ip / opened_at of every tunnel and page becomes one mask command;
# missing or null fields are skipped.
m1_json='{"success":true,"result":[
  {"id":"t1","connections":[
    {"colo_name":"nrt01","origin_ip":"192.0.2.10","opened_at":"2026-01-01T00:00:00Z"},
    {"colo_name":"nrt02","origin_ip":"192.0.2.10","opened_at":"2026-01-01T00:00:01Z"}]},
  {"id":"t2","connections":[{"origin_ip":"198.51.100.7","opened_at":null}]},
  {"id":"t3"}]}
{"success":true,"result":[{"id":"t4","connections":[{"origin_ip":"203.0.113.5"}]}]}'
m1_want='::add-mask::192.0.2.10
::add-mask::198.51.100.7
::add-mask::2026-01-01T00:00:00Z
::add-mask::2026-01-01T00:00:01Z
::add-mask::203.0.113.5'
expect "M1 masks every connection value" "$m1_want" "$("$script" --from-json <<<"$m1_json")"

# M2: tunnels without connections give no mask command.
expect "M2 no connections, no masks" "" "$("$script" --from-json <<<'{"success":true,"result":[{"id":"t1","connections":[]}]}')"

# M3: a target without a tunnel resource needs neither the API nor the token.
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/terraform/cloudflare/b0xp.io/dns-only"
printf 'resource "cloudflare_dns_record" "x" {}\n' >"$tmp/terraform/cloudflare/b0xp.io/dns-only/dns.tf"
set +e
m3_out="$(cd "$tmp" && env -u CLOUDFLARE_API_TOKEN TFACTION_TARGET=terraform/cloudflare/b0xp.io/dns-only "$script" 2>&1)"
m3_rc=$?
set -e
expect "M3 target without a tunnel passes without a token" "0" "$m3_rc"
expect "M3 target without a tunnel prints no mask" "" "$(grep '::add-mask::' <<<"$m3_out" || true)"

# M4: a tunnel target without the token fails closed (the plan must not run unmasked).
mkdir -p "$tmp/terraform/cloudflare/b0xp.io/tun"
printf 'resource "cloudflare_zero_trust_tunnel_cloudflared" "x" {}\n' >"$tmp/terraform/cloudflare/b0xp.io/tun/tunnel.tf"
set +e
(cd "$tmp" && env -u CLOUDFLARE_API_TOKEN TFACTION_TARGET=terraform/cloudflare/b0xp.io/tun "$script" >/dev/null 2>&1)
m4_rc=$?
set -e
if [[ "$m4_rc" -ne 0 ]]; then
  echo "ok: M4 tunnel target without a token fails"
else
  echo "FAIL: M4 tunnel target without a token passed"
  failures=$((failures + 1))
fi

# M5: the tfcmt mask on the plan step removes origin_ip / opened_at from the comment text
# and leaves the other plan lines as they are.
masks="$(sed -n "s/^ *TFCMT_MASKS: '\(.*\)'$/\1/p" "$workflow")"
expect "M5 the plan step has one regexp TFCMT_MASKS" "1" "$(grep -c '^regexp:' <<<"$masks" || true)"
regex="${masks#regexp:}"
plan_in='      ~ connections       = [
          - {
              - colo_name      = "nrt01" -> null
              - opened_at      = "2026-01-01T00:00:00Z" -> null
              - origin_ip      = "192.0.2.10" -> null
            },
        ]
      ~ tunnel_secret     = (sensitive value)'
plan_want='      ~ connections       = [
          - {
              - colo_name      = "nrt01" -> null
              - *** -> null
              - *** -> null
            },
        ]
      ~ tunnel_secret     = (sensitive value)'
# tfcmt uses Go RE2; this pattern has the same meaning in POSIX ERE.
expect "M5 tfcmt mask hides origin_ip and opened_at" "$plan_want" "$(sed -E "s/${regex}/***/g" <<<"$plan_in")"

# M6: the mask step runs for Cloudflare targets before the tfaction plan step.
mask_line="$(grep -n 'run: .github/scripts/mask-tunnel-connections.sh' "$workflow" | cut -d: -f1 | head -n 1)"
plan_line="$(grep -n '^        id: plan$' "$workflow" | cut -d: -f1 | head -n 1)"
if [[ -n "$mask_line" && -n "$plan_line" && "$mask_line" -lt "$plan_line" ]]; then
  echo "ok: M6 the mask step comes before the plan step"
else
  echo "FAIL: M6 the mask step is missing or after the plan step (mask=${mask_line:-none} plan=${plan_line:-none})"
  failures=$((failures + 1))
fi

if [[ "$failures" -gt 0 ]]; then
  echo "${failures} failure(s)"
  exit 1
fi
echo "all passed"
