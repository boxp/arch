#!/usr/bin/env bash
# update-known-gap.jq の判定を、許す差分1種と許さない差分で確かめる(BOXP-1014)。
set -euo pipefail
filter="$(cd -- "$(dirname -- "$0")" && pwd)/update-known-gap.jq"
failed=0
check() {
  local name=$1 expected=$2 json=$3 actual
  actual=$(jq -f "$filter" <<<"$json")
  if [[ $actual == "$expected" ]]; then echo "PASS: $name"; else
    echo "FAIL: $name (actual: $actual, expected: $expected)"
    failed=1
  fi
}
plan() { # type actions before after after_unknown
  jq -n --arg t "$1" --argjson act "$2" --argjson b "$3" --argjson a "$4" --argjson au "$5" \
    '{resource_changes:[{type:$t,change:{actions:$act,before:$b,after:$a,after_unknown:$au}}]}'
}
au='{"version":true,"tags":{},"tags_all":{}}'
check description-only true "$(plan aws_ssm_parameter '["update"]' '{"description":"","value":"x","version":2}' '{"description":"d","value":"x"}' "$au")"
check description-null true "$(plan aws_ssm_parameter '["update"]' '{"description":null,"value":"x","version":2}' '{"description":"d","value":"x"}' "$au")"
check value-changed false "$(plan aws_ssm_parameter '["update"]' '{"description":null,"value":"x"}' '{"description":"d","value":"y"}' "$au")"
check description-replaced false "$(plan aws_ssm_parameter '["update"]' '{"description":"old","value":"x"}' '{"description":"d","value":"x"}' "$au")"
check other-type false "$(plan aws_iam_user '["update"]' '{"description":null}' '{"description":"d"}' "$au")"
check replace false "$(plan aws_ssm_parameter '["delete","create"]' '{"description":null}' '{"description":"d"}' "$au")"
check other-unknown false "$(plan aws_ssm_parameter '["update"]' '{"description":null}' '{"description":"d"}' '{"version":true,"tags":{"a":true}}')"
check no-change false '{"resource_changes":[{"type":"aws_ssm_parameter","change":{"actions":["no-op"]}}]}'
check output-change false "$(plan aws_ssm_parameter '["update"]' '{"description":null}' '{"description":"d"}' "$au" | jq '.output_changes={o:{actions:["update"]}}')"
exit "$failed"
