#!/usr/bin/env bash
# Decide whether a pull_request_target run may use a pre-switch workflow
# definition (plan json/binary uploaded to public Artifacts).
# Spec: arch-required-ci spec section 12 (BOXP-991 / INC-10 AI-2).
#
# Input (env):
#   CREATED_AT  run created_at, UTC "YYYY-MM-DDTHH:MM:SSZ" (unchanged by Re-run)
#   BASE_REFS   newline-separated base refs of the run's pull requests
#               (empty = unknown)
#   CUTOFF      optional override of the switch time (tests only)
# Output (stdout): "allow" or "cancel <reason>". Exit 2 on invalid input.
set -euo pipefail
export LC_ALL=C

# Merge of #16084: plan_file_s3 configured at the root for every target.
cutoff=${CUTOFF:-2026-12-04T00:24:38Z}
created=${CREATED_AT:-}
iso='^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$'

if [[ ! "$created" =~ $iso || ! "$cutoff" =~ $iso ]]; then
  echo "invalid CREATED_AT or CUTOFF: '${created}' '${cutoff}'" >&2
  exit 2
fi

# Same fixed-width UTC format, so string order equals time order.
if [[ "$created" < "$cutoff" ]]; then
  echo "cancel r28-pre-cutoff"
  exit 0
fi

known=0
while IFS= read -r base; do
  [[ -n "$base" ]] || continue
  known=1
  if [[ "$base" != "main" ]]; then
    echo "cancel r27-non-main-base"
    exit 0
  fi
done <<<"${BASE_REFS:-}"

if ((known == 0)); then
  echo "cancel base-unknown"
  exit 0
fi

echo "allow"
