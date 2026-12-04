#!/usr/bin/env bash
# BOXP-1014: hide the connection details of Cloudflare tunnels from the public PR plan log.
#
# An in-place update of cloudflare_zero_trust_tunnel_cloudflared (for example a tunnel
# token rotation) makes `terraform plan` print the computed `connections` of the tunnel,
# which carry the connector's source IP (origin_ip) and connection time (opened_at).
# The plan log of this public repository is readable by anyone, so register those values
# with `::add-mask::` before the plan runs. The PR comment is masked separately by
# TFCMT_MASKS on the plan step (tfcmt does not see GitHub's log masks).
#
# Usage:
#   TFACTION_TARGET=terraform/cloudflare/... CLOUDFLARE_API_TOKEN=... mask-tunnel-connections.sh
#     Fetches every tunnel of the target's Cloudflare account and prints the mask commands.
#     Does nothing for a target without a cloudflare_zero_trust_tunnel_cloudflared resource.
#     Fails (non-zero) when the values cannot be fetched, so that the plan does not run unmasked.
#   mask-tunnel-connections.sh --from-json < tunnels.json
#     Prints the mask commands for the tunnel list responses on stdin (used by the test).
set -euo pipefail

# Prints one `::add-mask::VALUE` line per distinct non-empty origin_ip / opened_at found in
# the Cloudflare "List Cloudflare Tunnels" responses on stdin (one or more JSON documents).
print_masks() {
  jq -r '.result[]?.connections[]? | (.origin_ip, .opened_at) | select(type == "string" and . != "")' |
    sort -u |
    while IFS= read -r value; do
      printf '::add-mask::%s\n' "$value"
    done
}

if [[ "${1-}" == --from-json ]]; then
  print_masks
  exit 0
fi

: "${TFACTION_TARGET:?TFACTION_TARGET is required}"

if ! grep -qs 'resource "cloudflare_zero_trust_tunnel_cloudflared"' "${TFACTION_TARGET}"/*.tf; then
  echo "No Cloudflare tunnel in ${TFACTION_TARGET}; nothing to mask."
  exit 0
fi

: "${CLOUDFLARE_API_TOKEN:?CLOUDFLARE_API_TOKEN is required}"

account_id="$(sed -n '/variable "account_id"/,/^}/s/.*default *= *"\([0-9a-f]\{32\}\)".*/\1/p' "${TFACTION_TARGET}/variables.tf" | head -n 1)"
if [[ -z "$account_id" ]]; then
  echo "::error::mask-tunnel-connections: no default account_id in ${TFACTION_TARGET}/variables.tf" >&2
  exit 1
fi

responses="$(mktemp)"
trap 'rm -f "$responses"' EXIT

page=1
while :; do
  # The token goes to curl on stdin (-H @-), not in argv.
  body="$(printf 'Authorization: Bearer %s\n' "$CLOUDFLARE_API_TOKEN" |
    curl -fsS --retry 3 -H @- \
      "https://api.cloudflare.com/client/v4/accounts/${account_id}/cfd_tunnel?is_deleted=false&per_page=100&page=${page}")"
  if [[ "$(jq -r '.success' <<<"$body")" != true ]]; then
    echo "::error::mask-tunnel-connections: the tunnel list request was not successful" >&2
    exit 1
  fi
  printf '%s\n' "$body" >>"$responses"
  total_pages="$(jq -r '.result_info.total_pages // 1' <<<"$body")"
  if [[ "$page" -ge "$total_pages" ]]; then
    break
  fi
  page=$((page + 1))
done

masks="$(print_masks <"$responses")"
# The runner reads workflow commands from stdout; it does not print the masked values.
if [[ -n "$masks" ]]; then
  printf "%s\n" "$masks"
fi
echo "Masked $(grep -c . <<<"$masks" || true) tunnel connection value(s) for ${TFACTION_TARGET}."
