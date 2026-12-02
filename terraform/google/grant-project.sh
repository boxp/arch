#!/usr/bin/env bash
# BOXP-902: 共通基盤（bootstrap.sh）の plan / apply 用サービスアカウントに、
# 本人管理下の Google Cloud プロジェクトへの権限を付け、実効 IAM を読み戻す。
#
# 方針（本人指示 BOXP-902。旧案の roles/editor・Longhorn / 基盤の除外は上書き）:
# - plan 用 SA（tfaction-plan）には roles/viewer だけ。
# - apply 用 SA（tfaction-apply）には roles/owner。
# - 対象は本人が見える ACTIVE なプロジェクトすべて（boxp-longhorn-drive と基盤 boxp-terraform-ci も含む）。
# - 個人アカウント（組織なし）では上位で継承させる場所がないため、将来のプロジェクトは作成後に
#   PROJECT_ID を指定して 1 回実行する。
#
# owner を付ける前に、apply 用 SA を借用できるのが信頼済みの main の実行経路
# （boxp/arch の .github/workflows/apply.yaml が main への push で動いたときだけ）に限られていることを
# 読み取りで確かめ、満たさなければ何も付けずに止まる（bootstrap.sh の再実行を案内する）。
# 権限が拒否されたときに別の役割へ置き換えることはしない（理由を表示して止まる）。
# 請求先には触れない。鍵ファイルは作らない。何度実行しても同じ結果になる。
#
# 使い方: bash grant-project.sh --all           見える ACTIVE なプロジェクトすべてに付けて読み戻す
#         bash grant-project.sh PROJECT_ID ...  指定したプロジェクトに付けて読み戻す
#         bash grant-project.sh --check         付けずに、見えるプロジェクトすべてを読み戻すだけ
#   環境変数 HOST_PROJECT（既定: boxp-terraform-ci、bootstrap.sh と同じ）で基盤プロジェクトを指定できる。
set -euo pipefail

log() { printf '[grant-project] %s\n' "$*" >&2; }
die() {
  printf '[grant-project] 停止: %s\n' "$*" >&2
  exit 1
}

HOST_PROJECT="${HOST_PROJECT:-boxp-terraform-ci}"
PLAN_SA="tfaction-plan@${HOST_PROJECT}.iam.gserviceaccount.com"
APPLY_SA="tfaction-apply@${HOST_PROJECT}.iam.gserviceaccount.com"
PLAN_ROLE="roles/viewer"
APPLY_ROLE="roles/owner"
# Provider の ID と、apply 用 SA を借りられる唯一の経路（TF_APPLY_EXPR 等）は bootstrap.sh と共有する。
# shellcheck source=terraform/google/apply-path.sh
source "$(dirname "${BASH_SOURCE[0]}")/apply-path.sh"

[[ $# -ge 1 ]] || die "使い方: bash grant-project.sh --all | --check | PROJECT_ID ..."
MODE="grant"
case "$1" in
  --all)
    [[ $# -eq 1 ]] || die "--all に役割などの引数は付けません（plan=$PLAN_ROLE / apply=$APPLY_ROLE で固定）"
    ;;
  --check)
    [[ $# -eq 1 ]] || die "--check に引数は付けません"
    MODE="check"
    ;;
  roles/*) die "役割は指定しません（plan=$PLAN_ROLE / apply=$APPLY_ROLE で固定。BOXP-902）" ;;
  -*) die "不明なオプション: $1" ;;
esac

command -v gcloud >/dev/null || die "gcloud がありません（Google Cloud Shell で実行してください）"
command -v jq >/dev/null || die "jq がありません（Google Cloud Shell で実行してください）"

list_projects() {
  gcloud projects list --filter='lifecycleState:ACTIVE' --format='value(projectId)'
}

# owner を付ける前の確認: apply 用 SA を借りられる主体が、信頼済み main の経路だけか。
verify_trusted_apply_path() {
  local number provider mapping condition members expected keys
  number="$(gcloud projects describe "$HOST_PROJECT" --format='value(projectNumber)' 2>/dev/null || true)"
  [[ -n "$number" ]] || die "基盤プロジェクト $HOST_PROJECT を読めません（bootstrap.sh を先に実行してください）"

  provider="$(gcloud iam workload-identity-pools providers describe "$PROVIDER_ID" \
    --project "$HOST_PROJECT" --location global --workload-identity-pool "$POOL_ID" \
    --format=json 2>/dev/null)" ||
    die "OIDC Provider $PROVIDER_ID を読めません（bootstrap.sh を先に実行してください。owner は付けていません）"
  # 部分一致では「既存の式 || true」のような緩い式も通ってしまうため、bootstrap.sh と同じ式と完全一致で比べる。
  mapping="$(jq -er --arg k "attribute.${APPLY_ATTRIBUTE}" '.attributeMapping[$k] // empty' <<<"$provider" 2>/dev/null)" || mapping=""
  if [[ "$mapping" != "$TF_APPLY_EXPR" ]]; then
    log "Provider の attribute.$APPLY_ATTRIBUTE: ${mapping:-（なし）}"
    log "期待する式: $TF_APPLY_EXPR"
    die "OIDC Provider の attribute.$APPLY_ATTRIBUTE が「apply.yaml の main push だけ」の式と一致しません。先に bash bootstrap.sh を再実行してください（owner は付けていません）"
  fi
  # リポジトリを不変 ID で絞る条件も完全一致で確かめる（緩められていれば他リポジトリからも借りられる）
  condition="$(jq -er '.attributeCondition // empty' <<<"$provider" 2>/dev/null)" || condition=""
  if [[ "$condition" != "$PROVIDER_ATTRIBUTE_CONDITION" ]]; then
    log "Provider の attribute condition: ${condition:-（なし）}"
    log "期待する条件: $PROVIDER_ATTRIBUTE_CONDITION"
    die "OIDC Provider の attribute condition が boxp/arch の不変 ID だけになっていません。先に bash bootstrap.sh を再実行してください（owner は付けていません）"
  fi

  expected="principalSet://iam.googleapis.com/projects/${number}/locations/global/workloadIdentityPools/${POOL_ID}/attribute.${APPLY_ATTRIBUTE}/${APPLY_ATTRIBUTE_VALUE}"
  # apply 用 SA 自身に付いた許可（借用・トークン作成など）すべての主体
  members="$(gcloud iam service-accounts get-iam-policy "$APPLY_SA" --project "$HOST_PROJECT" \
    --flatten='bindings[].members' --format='value(bindings.role,bindings.members)' 2>/dev/null)" ||
    die "$APPLY_SA の IAM を読めません（bootstrap.sh を先に実行してください）"
  if [[ "$members" != "roles/iam.workloadIdentityUser"$'\t'"$expected" ]]; then
    log "apply 用 SA に付いている許可:"
    printf '%s\n' "${members:-（なし）}" >&2
    die "apply 用 SA を借りられる主体が「apply.yaml の main push」だけではありません。bash bootstrap.sh を再実行して借用条件を絞ってから実行してください（owner は付けていません）"
  fi

  # 一覧を取れないとき（権限不足・API エラー）を「鍵なし」と扱わない。確かめられなければ止まる。
  keys="$(gcloud iam service-accounts keys list --iam-account "$APPLY_SA" --project "$HOST_PROJECT" \
    --managed-by user --format='value(name)')" ||
    die "$APPLY_SA の鍵一覧を読めません。ユーザー管理鍵がないことを確かめられないため止めます（owner は付けていません。上の gcloud の表示を作業担当に返してください）"
  if [[ -n "$keys" ]]; then
    die "$APPLY_SA にユーザー管理の鍵があります。鍵なし運用の前提が崩れるため止めます（owner は付けていません）"
  fi
  log "確認: apply 用 SA を借りられるのは apply.yaml の main push だけ・鍵なし"
}

grant() {
  gcloud projects add-iam-policy-binding "$1" \
    --member "serviceAccount:$2" --role "$3" --condition None >/dev/null
}

# 実効 IAM の読戻し（条件なしの binding に入っているか）
has_binding() {
  local project="$1" member="$2" role="$3"
  local policy
  policy="$(gcloud projects get-iam-policy "$project" \
    --flatten='bindings[].members' \
    --format='value(bindings.role,bindings.members,bindings.condition.title)' 2>/dev/null)" || return 1
  awk -F'\t' -v r="$role" -v m="serviceAccount:${member}" \
    '$1 == r && $2 == m && $3 == "" { found = 1 } END { exit !found }' <<<"$policy"
}

readback() {
  local project="$1" plan="NG" apply="NG"
  has_binding "$project" "$PLAN_SA" "$PLAN_ROLE" && plan="OK"
  has_binding "$project" "$APPLY_SA" "$APPLY_ROLE" && apply="OK"
  printf '%s\tplan=%s:%s\tapply=%s:%s\n' "$project" "$PLAN_ROLE" "$plan" "$APPLY_ROLE" "$apply"
  [[ "$plan" == OK && "$apply" == OK ]]
}

if [[ "$MODE" == check || "$1" == --all ]]; then
  mapfile -t projects < <(list_projects)
  [[ ${#projects[@]} -gt 0 ]] || die "見えるプロジェクトがありません"
else
  projects=("$@")
  for p in "${projects[@]}"; do
    gcloud projects describe "$p" --format='value(projectId)' >/dev/null 2>&1 ||
      die "プロジェクト $p が見つからないか、読む権限がありません（新規作成はしません）"
  done
fi

failed=()
if [[ "$MODE" == grant ]]; then
  verify_trusted_apply_path
  for p in "${projects[@]}"; do
    log "プロジェクト $p: plan 用に $PLAN_ROLE、apply 用に $APPLY_ROLE を付けます"
    if ! grant "$p" "$PLAN_SA" "$PLAN_ROLE" || ! grant "$p" "$APPLY_SA" "$APPLY_ROLE"; then
      # 別の役割へ置き換えない。理由（上の gcloud の表示）を残して次へ進み、最後に失敗として返す。
      log "  $p への付与が拒否されました（別の役割では代用しません）"
      failed+=("$p")
    fi
  done
fi

printf '\n読み戻し（project / plan / apply）:\n'
ng=0
for p in "${projects[@]}"; do
  readback "$p" || ng=$((ng + 1))
done

if ((${#failed[@]} > 0)); then
  die "付与できなかったプロジェクト: ${failed[*]}（上の gcloud のエラーを作業担当に返してください）"
fi
((ng == 0)) || die "読み戻しで ${ng} 件が方針どおりではありません"
log "完了: ${#projects[@]} 件すべて plan=$PLAN_ROLE / apply=$APPLY_ROLE（$PLAN_SA / $APPLY_SA）"
