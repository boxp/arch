#!/usr/bin/env bash
# BOXP-892: 共通基盤（bootstrap.sh）の plan / apply 用サービスアカウントに、
# 本人管理下の Google Cloud プロジェクト 1 つへの権限を付ける。
#
# - 個人アカウント（組織なし）では、プロジェクトより上に権限を継承させる場所がない。
#   そのため既存・将来のプロジェクトそれぞれで、本人が 1 回ずつ実行する。
#   （サービスアカウントは組織の外でプロジェクトを作れないため、新しいプロジェクトは本人が作る）
# - plan 用には必ず roles/viewer だけを付ける。
# - apply 用には roles/viewer と、引数で渡した役割だけを付ける（引数がなければ viewer だけ）。
#   例: 一般的なリソースを Terraform で作る → roles/editor
#       IAM の許可もコードで管理する       → roles/resourcemanager.projectIamAdmin も
# - 請求先には触れない。鍵ファイルは作らない。何度実行しても同じ結果になる。
#
# 使い方: bash grant-project.sh PROJECT_ID [APPLY_ROLE ...]
#         bash grant-project.sh --all [APPLY_ROLE ...]
#   --all: 実行者が見える ACTIVE なプロジェクトすべてに、同じ plan / apply の SA ペアで付ける（既存分を 1 回で）。
#          将来のプロジェクトは作成後に PROJECT_ID 指定で 1 回実行する（組織がないため自動継承はない）。
#   環境変数 HOST_PROJECT（既定: boxp-terraform-ci、bootstrap.sh と同じ）で基盤プロジェクトを指定できる。
set -euo pipefail

log() { printf '[grant-project] %s\n' "$*" >&2; }
die() {
  printf '[grant-project] 停止: %s\n' "$*" >&2
  exit 1
}

[[ $# -ge 1 ]] || die "使い方: bash grant-project.sh PROJECT_ID|--all [APPLY_ROLE ...]"
TARGET="$1"
shift
HOST_PROJECT="${HOST_PROJECT:-boxp-terraform-ci}"
PLAN_SA="${PLAN_SA:-tfaction-plan@${HOST_PROJECT}.iam.gserviceaccount.com}"
APPLY_SA="${APPLY_SA:-tfaction-apply@${HOST_PROJECT}.iam.gserviceaccount.com}"
# Longhorn 試験のプロジェクトは CD-01 の範囲だけ（bootstrap.sh が付ける）。ここでは付けない。
LONGHORN_PROJECT="boxp-longhorn-drive"

command -v gcloud >/dev/null || die "gcloud がありません（Google Cloud Shell で実行してください）"

for role in "$@"; do
  case "$role" in
    roles/owner) die "roles/owner は付けません（必要な役割を個別に指定してください）" ;;
    roles/*) ;;
    *) die "役割は roles/ で始まる名前で指定してください: $role" ;;
  esac
done

grant() {
  gcloud projects add-iam-policy-binding "$1" \
    --member "serviceAccount:$2" --role "$3" --condition None >/dev/null
  log "  $2 に $3（$1 だけ）"
}

grant_project() {
  local project="$1"
  shift
  log "プロジェクト $project に権限を付けます"
  grant "$project" "$PLAN_SA" roles/viewer
  grant "$project" "$APPLY_SA" roles/viewer
  for role in "$@"; do
    grant "$project" "$APPLY_SA" "$role"
  done
}

if [[ "$TARGET" == "--all" ]]; then
  mapfile -t projects < <(gcloud projects list --filter='lifecycleState:ACTIVE' --format='value(projectId)')
  [[ ${#projects[@]} -gt 0 ]] || die "見えるプロジェクトがありません"
  count=0
  for p in "${projects[@]}"; do
    if [[ "$p" == "$LONGHORN_PROJECT" ]]; then
      log "$p は除外（bootstrap.sh が試験範囲の権限だけを付ける。BOXP-892 CD-01）"
      continue
    fi
    if [[ "$p" == "$HOST_PROJECT" ]]; then
      log "$p は除外（基盤プロジェクト。Terraform で管理するリソースを置かない）"
      continue
    fi
    grant_project "$p" "$@"
    count=$((count + 1))
  done
  log "完了: 同じ SA ペア（$PLAN_SA / $APPLY_SA）で ${count} 件"
else
  gcloud projects describe "$TARGET" --format='value(projectId)' >/dev/null 2>&1 ||
    die "プロジェクト $TARGET が見つからないか、読む権限がありません（新規作成はしません）"
  [[ "$TARGET" != "$LONGHORN_PROJECT" ]] ||
    die "$TARGET の権限は bootstrap.sh が試験範囲（viewer + serviceUsageAdmin）だけで付けます（BOXP-892 CD-01）"
  grant_project "$TARGET" "$@"
fi
