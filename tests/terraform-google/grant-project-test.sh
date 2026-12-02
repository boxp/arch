#!/usr/bin/env bash
# BOXP-902: terraform/google/grant-project.sh を gcloud のスタブで確かめる。
# 期待値はチケットの方針（plan=roles/viewer / apply=roles/owner、Longhorn・基盤も含む全プロジェクト、
# apply の借用が apply.yaml の main push に限られていなければ付けない、拒否時に別の役割で代用しない）から書いている。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SCRIPT="$ROOT/terraform/google/grant-project.sh"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

PLAN="serviceAccount:tfaction-plan@boxp-terraform-ci.iam.gserviceaccount.com"
APPLY="serviceAccount:tfaction-apply@boxp-terraform-ci.iam.gserviceaccount.com"
POOL="projects/894902024592/locations/global/workloadIdentityPools/github-actions"
TRUSTED="principalSet://iam.googleapis.com/$POOL/attribute.tf_apply/trusted"
OLD="principalSet://iam.googleapis.com/$POOL/attribute.event_ref/push:refs/heads/main"
GOOD_MAPPING="(assertion.event_name == 'push' && assertion.ref == 'refs/heads/main' && assertion.job_workflow_ref == 'boxp/arch/.github/workflows/apply.yaml@refs/heads/main') ? 'trusted' : 'untrusted'"

mkdir -p "$WORK/bin"
cat >"$WORK/bin/gcloud" <<'STUB'
#!/usr/bin/env bash
# 状態: $STUB_DIR/bindings（project<TAB>role<TAB>member）、calls（全呼び出し）
printf '%s\n' "$*" >>"$STUB_DIR/calls"
arg() { # --name の値
  local want="$1"; shift
  while [[ $# -gt 0 ]]; do [[ "$1" == "$want" ]] && { printf '%s' "$2"; return; }; shift; done
}
case "$1 $2" in
  "projects list") printf '%s\n' $STUB_PROJECTS ;;
  "projects describe")
    if [[ " $STUB_PROJECTS " == *" $3 "* ]]; then
      [[ "$*" == *projectNumber* ]] && echo 894902024592 || echo "$3"
    else exit 1; fi ;;
  "projects add-iam-policy-binding")
    if [[ " ${STUB_DENY:-} " == *" $3 "* ]]; then echo "ERROR: PERMISSION_DENIED $3" >&2; exit 1; fi
    printf '%s\t%s\t%s\n' "$3" "$(arg --role "$@")" "$(arg --member "$@")" >>"$STUB_DIR/bindings" ;;
  "projects get-iam-policy")
    { grep -F "$3"$'\t' "$STUB_DIR/bindings" 2>/dev/null || true; } | cut -f2,3 | sed 's/$/\t/' ;;
  "iam workload-identity-pools")
    printf '{\n  "attributeMapping": {\n    "attribute.tf_apply": "%s",\n    "google.subject": "assertion.sub"\n  }\n}\n' "${STUB_MAPPING:-}" ;;
  "iam service-accounts")
    case "$3" in
      get-iam-policy) printf '%b' "${STUB_SA_POLICY:-}" ;;
      keys) printf '%s' "${STUB_KEYS:-}" ;;
    esac ;;
  *) echo "unexpected: $*" >&2; exit 2 ;;
esac
STUB
chmod +x "$WORK/bin/gcloud"

pass=0
fail=0
# run NAME EXPECTED_RC [ARGS...]（環境変数 STUB_* で状況を決める）
run() {
  local name="$1" want="$2"
  shift 2
  export STUB_DIR="$WORK/$name"
  mkdir -p "$STUB_DIR"
  : >"$STUB_DIR/bindings"
  : >"$STUB_DIR/calls"
  local rc=0
  PATH="$WORK/bin:$PATH" bash "$SCRIPT" "$@" >"$STUB_DIR/out" 2>"$STUB_DIR/err" || rc=$?
  if [[ "$rc" != "$want" ]]; then
    echo "FAIL $name: rc=$rc want=$want"
    cat "$STUB_DIR/err"
    fail=$((fail + 1))
    return 1
  fi
}
check() { # NAME DESCRIPTION COMMAND...
  local name="$1" desc="$2"
  shift 2
  if "$@"; then pass=$((pass + 1)); else
    echo "FAIL $name: $desc"
    fail=$((fail + 1))
  fi
}
adds() { grep -c ' add-iam-policy-binding ' "$WORK/$1/calls" || true; }
has() { grep -qxF "$2"$'\t'"$3"$'\t'"$4" "$WORK/$1/bindings"; }

export STUB_PROJECTS="boxp-terraform-ci boxp-longhorn-drive other-app"
export STUB_MAPPING="$GOOD_MAPPING"
export STUB_SA_POLICY="roles/iam.workloadIdentityUser\t$TRUSTED\n"
export STUB_KEYS=""

# 1. 信頼済み経路のみ・--all: 基盤と Longhorn を含む全プロジェクトに plan=viewer / apply=owner、読戻し OK
if run all-ok 0 --all; then
  for p in $STUB_PROJECTS; do
    check all-ok "$p plan viewer" has all-ok "$p" roles/viewer "$PLAN"
    check all-ok "$p apply owner" has all-ok "$p" roles/owner "$APPLY"
  done
  check all-ok "付与は 3×2=6 回だけ" test "$(adds all-ok)" = 6
  check all-ok "editor 等を付けない" bash -c "! grep -E 'roles/(editor|serviceusage)' '$WORK/all-ok/bindings'"
  check all-ok "読戻し 3 件 OK" test "$(grep -c 'plan=roles/viewer:OK.*apply=roles/owner:OK' "$WORK/all-ok/out")" = 3
fi

# 2. 旧条件（main push の全ワークフロー）が残っている → 何も付けずに止まる
STUB_SA_POLICY="roles/iam.workloadIdentityUser\t$OLD\nroles/iam.workloadIdentityUser\t$TRUSTED\n" run old-path 1 --all &&
  check old-path "付与 0 回" test "$(adds old-path)" = 0

# 3. Provider に tf_apply の式がない → 止まる
STUB_MAPPING="" run no-mapping 1 --all && check no-mapping "付与 0 回" test "$(adds no-mapping)" = 0

# 4. apply SA に別の主体（トークン作成者）がいる → 止まる
STUB_SA_POLICY="roles/iam.workloadIdentityUser\t$TRUSTED\nroles/iam.serviceAccountTokenCreator\tuser:x@example.com\n" run extra-member 1 --all &&
  check extra-member "付与 0 回" test "$(adds extra-member)" = 0

# 5. ユーザー管理の鍵がある → 止まる
STUB_KEYS="projects/x/keys/abc" run has-key 1 --all && check has-key "付与 0 回" test "$(adds has-key)" = 0

# 6. 役割を引数で渡す → 拒否（方針の固定）
run role-arg 1 --all roles/editor && check role-arg "付与 0 回" test "$(adds role-arg)" = 0
run role-arg2 1 roles/editor && check role-arg2 "付与 0 回" test "$(adds role-arg2)" = 0

# 7. 1 つのプロジェクトで拒否 → 別の役割で代用せず、他は付けて、失敗で終わる
if STUB_DENY="other-app" run deny 1 --all; then
  check deny "他 2 件は付与" has deny boxp-longhorn-drive roles/owner "$APPLY"
  check deny "代用の役割なし" bash -c "! grep -E 'roles/(editor|viewer).*tfaction-apply|other-app.*roles/(editor|serviceusage)' '$WORK/deny/calls'"
  check deny "拒否先を報告" grep -q 'other-app' "$WORK/deny/err"
  check deny "読戻しで NG を出す" grep -q $'other-app\tplan=roles/viewer:NG' "$WORK/deny/out"
fi

# 8. --check は付けずに読み戻すだけ（未付与なら失敗）
run check-only 1 --check && check check-only "付与 0 回" test "$(adds check-only)" = 0

# 9. PROJECT_ID 指定（将来のプロジェクト）: そのプロジェクトだけ。Longhorn も拒否しない
if run single 0 boxp-longhorn-drive; then
  check single "付与は 2 回" test "$(adds single)" = 2
  check single "Longhorn に owner" has single boxp-longhorn-drive roles/owner "$APPLY"
fi
run missing 1 no-such-project && check missing "付与 0 回" test "$(adds missing)" = 0

echo "pass=$pass fail=$fail"
((fail == 0))
