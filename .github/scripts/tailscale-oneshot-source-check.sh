#!/usr/bin/env bash
# Check the HCL change behind the one-time Tailscale identity job in apply.yaml
# (BOXP-937, stage 3 PR-A, rule R0). Spec: Obsidian Projects/arch-required-ci-migration/spec.md
# section 7.
#
# The plan JSON does not show everything apply runs (ephemeral resources, the exact output
# expression), so before any privileged init/plan this check requires the pushed change itself
# to be only the append of the expected identity and output blocks (fail-closed: anything else
# is rejected).
#
# Inputs (environment):
#   BEFORE    github.event.before of the push
#   AFTER     github.sha of the push
#   REPO_DIR  git checkout that has both commits (default: .)
# Exit status: 0 when the change is allowed, 1 otherwise.
set -euo pipefail

: "${BEFORE:?}" "${AFTER:?}"
repo="${REPO_DIR:-.}"
tf_dir='terraform/tailscale/lolice'
wif="${tf_dir}/wif.tf"
outputs="${tf_dir}/outputs.tf"

reject() {
  echo "source check: reject: $1"
  exit 1
}

if [[ ! "$BEFORE" =~ ^[0-9a-f]{40}$ ]] || [[ "$BEFORE" =~ ^0+$ ]]; then
  reject "before (${BEFORE}) is not a commit"
fi
if ! git -C "$repo" merge-base --is-ancestor "$BEFORE" "$AFTER" 2>/dev/null; then
  reject "before is not an ancestor of after"
fi

# Changed files: wif.tf and outputs.tf must both change; only docs/project_docs/** may also change.
changed="$(git -C "$repo" diff --name-only --no-renames "$BEFORE" "$AFTER")"
for f in "$wif" "$outputs"; do
  grep -qxF "$f" <<<"$changed" || reject "${f} is not changed"
done
others="$(grep -vxF -e "$wif" -e "$outputs" <<<"$changed" | grep -v '^docs/project_docs/' || true)"
if [ -n "$others" ]; then
  reject "other files changed: $(tr '\n' ' ' <<<"$others")"
fi

# appended FILE: print the text appended to FILE (after == before + appended).
appended() {
  local before_file="${work}/before" after_file="${work}/after" size
  git -C "$repo" show "${BEFORE}:$1" >"$before_file" || return 1
  git -C "$repo" show "${AFTER}:$1" >"$after_file" || return 1
  size="$(wc -c <"$before_file")"
  if [ "$size" -gt 0 ] && [ "$(tail -c 1 "$before_file" | od -An -c | tr -d ' ')" != '\n' ]; then
    return 1
  fi
  cmp -s -n "$size" "$before_file" "$after_file" || return 1
  [ "$(wc -c <"$after_file")" -gt "$size" ] || return 1
  tail -c "+$((size + 1))" "$after_file"
}

# normalize: drop blank and comment-only lines, trim, collapse blanks, and replace a plain
# description string by a placeholder. Any other text is kept as it is.
normalize() {
  sed -E -e 's/[[:space:]]+/ /g' -e 's/^ //' -e 's/ $//' \
    | grep -Ev '^$|^#|^//' \
    | sed -E 's|^description = "[A-Za-z0-9 ._:/()-]*"$|description = <DESCRIPTION>|' || true
}

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

wif_added="$(appended "$wif")" || reject "${wif} is not only an append to its end"
outputs_added="$(appended "$outputs")" || reject "${outputs} is not only an append to its end"

identity_template() {
  # identity_template WORKFLOW_REF(0|1) JOB_WORKFLOW_REF(0|1)
  cat <<'EOF'
resource "tailscale_federated_identity" "github_actions_arch_ci_plan_pr" {
description = <DESCRIPTION>
issuer = "https://token.actions.githubusercontent.com"
subject = "repo:boxp/arch:pull_request"
scopes = [
"policy_file:read",
"devices:core:read",
"devices:posture_attributes:read",
"auth_keys:read",
"federated_keys:read",
]
tags = ["tag:subnet-router"]
custom_claim_rules = {
repository = "boxp/arch"
event_name = "pull_request"
base_ref = "main"
EOF
  if [ "$1" = 1 ]; then echo 'workflow_ref = "boxp/arch/.github/workflows/test.yaml@refs/pull/*/merge"'; fi
  if [ "$2" = 1 ]; then echo 'job_workflow_ref = "boxp/arch/.github/workflows/wc-plan.yaml@refs/pull/*/merge"'; fi
  cat <<'EOF'
}
depends_on = [tailscale_acl.this]
}
EOF
}

output_template='output "arch_ci_plan_pr_wif_client_id" {
description = <DESCRIPTION>
value = tailscale_federated_identity.github_actions_arch_ci_plan_pr.id
}'

wif_norm="$(normalize <<<"$wif_added")"
matched=false
for w in 0 1; do
  for j in 0 1; do
    if [ "$wif_norm" = "$(identity_template "$w" "$j")" ]; then
      matched=true
    fi
  done
done
if [ "$matched" != true ]; then
  reject "the text appended to ${wif} is not exactly the expected read only identity"
fi
if [ "$(normalize <<<"$outputs_added")" != "$output_template" ]; then
  reject "the text appended to ${outputs} is not exactly the output of the new identity .id"
fi

echo "source check: ok: only the expected identity and its .id output are appended"
