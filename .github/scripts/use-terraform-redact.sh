#!/usr/bin/env bash
# BOXP-1014: put the terraform output filter (.github/scripts/terraform-redact/terraform)
# first in PATH for the later steps of this job, and fail the job when the filter would not
# be used or would find no real terraform. Run it right before the tfaction step that runs
# terraform, after every step that adds to PATH (GITHUB_PATH entries added later come first).
set -euo pipefail

: "${GITHUB_PATH:?GITHUB_PATH is required}"
filter_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/terraform-redact" && pwd)"
export PATH="${filter_dir}:${PATH}"

resolved="$(command -v terraform || true)"
if [[ "$resolved" != "${filter_dir}/terraform" ]]; then
  echo "::error::use-terraform-redact: terraform resolves to '${resolved}', not the filter" >&2
  exit 1
fi
if ! real="$(terraform --terraform-redact-which 2>/dev/null)"; then
  echo "::error::use-terraform-redact: the filter finds no real terraform in PATH" >&2
  exit 1
fi

printf '%s\n' "$filter_dir" >>"$GITHUB_PATH"
echo "terraform output is filtered by ${filter_dir}/terraform (real terraform: ${real})."
