#!/usr/bin/env bash
# Tests for ci-changed-files.sh (BOXP-937). The expected values come from the spec
# (Obsidian Projects/arch-required-ci-migration/spec.md, section 2a, examples F1-F10),
# not from the implementation. Each case builds a small repository with a base commit,
# a PR commit and a --no-ff merge commit (like refs/pull/N/merge).
# Usage: .github/scripts/test-ci-changed-files.sh
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
changed="${script_dir}/ci-changed-files.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

failures=0
n=0

g() {
  git -c user.name=test -c user.email=test@example.invalid -c init.defaultBranch=main \
    -c commit.gpgsign=false "$@"
}

# new_repo DIR: a base commit with a few files of every kind.
new_repo() {
  local dir="$1"
  mkdir -p "$dir"
  (
    cd "$dir"
    g init -q
    mkdir -p .github/workflows .github/scripts terraform/a terraform/x docs
    echo a >.github/workflows/x.yaml
    echo a >.github/scripts/a.sh
    echo a >terraform/a/main.tf
    echo a >terraform/x/main.tf
    echo a >docs/readme.md
    g add -A
    g commit -q -m base
    g checkout -q -b pr
  )
}

# merge DIR: merge the pr branch into main with a merge commit, leave HEAD on it.
merge() {
  (
    cd "$1"
    g checkout -q main
    g merge -q --no-ff -m merge pr
  )
}

# run DIR EXPECTED_SHA OUT: run the script, return its exit status.
run() {
  (cd "$1" && EXPECTED_SHA="$2" GITHUB_OUTPUT="$3" bash "$changed" >/dev/null 2>&1)
}

# expect NAME DIR KEY=VALUE...
expect() {
  local name="$1" dir="$2" out kv key want got bad=0
  shift 2
  n=$((n + 1))
  out="${work}/${name}.out"
  : >"$out"
  if ! run "$dir" "$(git -C "$dir" rev-parse HEAD)" "$out"; then
    echo "FAIL: ${name}: exited non-zero"
    failures=$((failures + 1))
    return
  fi
  for kv in "$@"; do
    key="${kv%%=*}"
    want="${kv#*=}"
    got="$(sed -n "s/^${key}=//p" "$out")"
    if [[ "$got" != "$want" ]]; then
      echo "FAIL: ${name}: ${key}=${got}, want ${want}"
      bad=1
    fi
  done
  if [[ "$bad" -ne 0 ]]; then
    failures=$((failures + 1))
    return
  fi
  echo "ok: ${name}"
}

# expect_reject NAME DIR EXPECTED_SHA
expect_reject() {
  n=$((n + 1))
  if run "$2" "$3" "${work}/$1.out"; then
    echo "FAIL: $1: accepted"
    failures=$((failures + 1))
    return
  fi
  echo "ok: $1"
}

all_filters=(ci-definition terraform update-aqua-checksums renovate-config-validator
  conftest-verify opa-fmt ghalint test-ansible lock-model model-replay hermes-agent-candidate)

# F1: a workflow changes.
d="${work}/f1"
new_repo "$d"
echo b >"$d/.github/workflows/x.yaml"
g -C "$d" commit -q -am f1
merge "$d"
expect F1-workflow "$d" ci-definition=true terraform=false ghalint=true

# F2: terraform changes.
d="${work}/f2"
new_repo "$d"
echo b >"$d/terraform/a/main.tf"
g -C "$d" commit -q -am f2
merge "$d"
expect F2-terraform "$d" terraform=true ci-definition=false

# F3: a CI script is renamed out of .github/ (the old path counts).
d="${work}/f3"
new_repo "$d"
g -C "$d" mv .github/scripts/a.sh docs/a.sh
g -C "$d" commit -q -m f3
merge "$d"
expect F3-rename-out "$d" ci-definition=true

# F4: 3,500 changes before a terraform change (no truncation).
d="${work}/f4"
new_repo "$d"
mkdir -p "$d/docs/many"
for i in $(seq 1 3500); do echo "$i" >"$d/docs/many/f${i}"; done
echo b >"$d/terraform/x/zz.tf"
mkdir -p "$d/terraform/z"
echo b >"$d/terraform/z/main.tf"
g -C "$d" add -A
g -C "$d" commit -q -m f4
merge "$d"
expect F4-many-files "$d" terraform=true

# F5: a terraform file is deleted.
d="${work}/f5"
new_repo "$d"
g -C "$d" rm -q terraform/x/main.tf
g -C "$d" commit -q -m f5
merge "$d"
expect F5-delete "$d" terraform=true

# F6: re-run of an old merge commit after the PR reverted its CI change.
d="${work}/f6"
new_repo "$d"
echo b >"$d/.github/workflows/x.yaml"
g -C "$d" commit -q -am f6-change
merge "$d"
old="$(g -C "$d" rev-parse HEAD)"
g -C "$d" checkout -q pr
echo a >"$d/.github/workflows/x.yaml"
g -C "$d" commit -q -am f6-revert
g -C "$d" checkout -q main
g -C "$d" reset -q --hard "${old}^1"
merge "$d"
g -C "$d" checkout -q "$old"
expect F6-rerun-old-merge "$d" ci-definition=true

# F7: HEAD is not a merge commit.
d="${work}/f7"
new_repo "$d"
echo b >"$d/docs/readme.md"
g -C "$d" commit -q -am f7
expect_reject F7-not-merge "$d" "$(g -C "$d" rev-parse HEAD)"

# F8: EXPECTED_SHA differs from HEAD.
d="${work}/f8"
new_repo "$d"
echo b >"$d/docs/readme.md"
g -C "$d" commit -q -am f8
merge "$d"
expect_reject F8-sha-mismatch "$d" "$(g -C "$d" rev-parse HEAD^1)"
expect_reject F8-sha-empty "$d" ""

# F9: only docs change: every filter is false.
d="${work}/f9"
new_repo "$d"
echo b >"$d/docs/readme.md"
g -C "$d" commit -q -am f9
merge "$d"
args=()
for f in "${all_filters[@]}"; do args+=("${f}=false"); done
expect F9-docs-only "$d" "${args[@]}"

# F10: rego files at the top level and deeper.
d="${work}/f10"
new_repo "$d"
echo b >"$d/foo.rego"
g -C "$d" add -A
g -C "$d" commit -q -m f10a
merge "$d"
expect F10-rego-top "$d" conftest-verify=true opa-fmt=true
d="${work}/f10b"
new_repo "$d"
mkdir -p "$d/policy/a"
echo b >"$d/policy/a/b.rego"
g -C "$d" add -A
g -C "$d" commit -q -m f10b
merge "$d"
expect F10-rego-deep "$d" conftest-verify=true opa-fmt=true

echo "${n} cases, ${failures} failures"
[[ "$failures" -eq 0 ]]
