#!/usr/bin/env bash
# BOXP-892: boxp/arch の GitHub Actions（tfaction）が Google Cloud プロジェクト
# boxp-longhorn-drive を Terraform で plan / apply できるようにする一度きりの準備。
#
# - 本人が Google Cloud Shell（ブラウザだけで使える、gcloud 入り）で 1 回実行する。
# - 何度実行しても同じ結果になる（既にあるものは作らない）。
# - 作るもの: Workload Identity Pool / OIDC Provider（boxp/arch だけを受け付ける）と、
#   このプロジェクトだけに権限を持つサービスアカウント 2 つ（plan=閲覧のみ、apply=閲覧+API 有効化）。
# - 作らないもの: 鍵ファイル・トークン（GitHub Actions は短期の資格情報だけを使う）、
#   請求先の紐づけ・変更・解除（既存の請求先はそのまま維持し、課金が有効でも止めない）、
#   組織・他プロジェクトへの権限。
# - 出力は秘密ではない（プロジェクト番号・Provider 名・サービスアカウントのメール）。
#
# 使い方: bash bootstrap.sh [PROJECT_ID]
set -euo pipefail

PROJECT_ID="${1:-boxp-longhorn-drive}"
POOL_ID="github-actions"
PROVIDER_ID="boxp-arch"
PLAN_SA_ID="tfaction-plan"
APPLY_SA_ID="tfaction-apply"
# boxp/arch と boxp の不変 ID（名前の付け替えで別リポジトリが同名になっても通さない）
GITHUB_REPOSITORY="boxp/arch"
GITHUB_REPOSITORY_ID="755165769"
GITHUB_REPOSITORY_OWNER_ID="1819576"

log() { printf '[bootstrap] %s\n' "$*" >&2; }
die() {
  printf '[bootstrap] 停止: %s\n' "$*" >&2
  exit 1
}

command -v gcloud >/dev/null || die "gcloud がありません（Google Cloud Shell で実行してください）"

project_number="$(gcloud projects describe "$PROJECT_ID" --format='value(projectNumber)' 2>/dev/null || true)"
[[ -n "$project_number" ]] || die "プロジェクト $PROJECT_ID が見つからないか、読む権限がありません（新規作成はしません）"
log "プロジェクト $PROJECT_ID (number=$project_number) を使います"

log "WIF と Terraform の読取に要る API を有効化します（請求先の有無に関係なく有効化できる）"
gcloud services enable \
  iam.googleapis.com \
  iamcredentials.googleapis.com \
  sts.googleapis.com \
  cloudresourcemanager.googleapis.com \
  serviceusage.googleapis.com \
  cloudbilling.googleapis.com \
  --project "$PROJECT_ID"

# 請求先は読むだけで、紐づけ・変更・解除はしない（BOXP-892 CD-03: 既存の請求有効状態と請求先を維持する）。
# 課金が有効でも止めない。読めなくても、このスクリプトは請求先に触れないので続ける。
billing_enabled="$(gcloud billing projects describe "$PROJECT_ID" --format='value(billingEnabled)' 2>/dev/null || echo unknown)"
case "$billing_enabled" in
  True | true) log "請求先: 有効（既存のまま維持します。変更・解除はしません）" ;;
  False | false | "") log "請求先: 紐づいていません（このまま。紐づけはしません）" ;;
  *) log "請求先: 状態を読めませんでした（請求先には触れないので続けます）" ;;
esac

if ! gcloud iam workload-identity-pools describe "$POOL_ID" \
  --project "$PROJECT_ID" --location global >/dev/null 2>&1; then
  log "Workload Identity Pool $POOL_ID を作ります"
  gcloud iam workload-identity-pools create "$POOL_ID" \
    --project "$PROJECT_ID" --location global \
    --display-name "GitHub Actions"
fi

attribute_mapping="google.subject=assertion.sub,attribute.repository=assertion.repository,attribute.repository_id=assertion.repository_id,attribute.ref=assertion.ref,attribute.event_ref=assertion.event_name + ':' + assertion.ref"
attribute_condition="assertion.repository_id=='${GITHUB_REPOSITORY_ID}' && assertion.repository_owner_id=='${GITHUB_REPOSITORY_OWNER_ID}'"

if ! gcloud iam workload-identity-pools providers describe "$PROVIDER_ID" \
  --project "$PROJECT_ID" --location global --workload-identity-pool "$POOL_ID" >/dev/null 2>&1; then
  log "OIDC Provider $PROVIDER_ID を作ります（$GITHUB_REPOSITORY だけ）"
  gcloud iam workload-identity-pools providers create-oidc "$PROVIDER_ID" \
    --project "$PROJECT_ID" --location global --workload-identity-pool "$POOL_ID" \
    --display-name "boxp/arch" \
    --issuer-uri "https://token.actions.githubusercontent.com" \
    --attribute-mapping "$attribute_mapping" \
    --attribute-condition "$attribute_condition"
else
  gcloud iam workload-identity-pools providers update-oidc "$PROVIDER_ID" \
    --project "$PROJECT_ID" --location global --workload-identity-pool "$POOL_ID" \
    --attribute-mapping "$attribute_mapping" \
    --attribute-condition "$attribute_condition" >/dev/null
fi

ensure_sa() {
  local id="$1" display="$2"
  local email="${id}@${PROJECT_ID}.iam.gserviceaccount.com"
  if ! gcloud iam service-accounts describe "$email" --project "$PROJECT_ID" >/dev/null 2>&1; then
    log "サービスアカウント $email を作ります"
    gcloud iam service-accounts create "$id" --project "$PROJECT_ID" --display-name "$display"
  fi
  printf '%s' "$email"
}

plan_sa="$(ensure_sa "$PLAN_SA_ID" "tfaction plan (read only)")"
apply_sa="$(ensure_sa "$APPLY_SA_ID" "tfaction apply (granted per project by grant-project.sh)")"

pool_name="projects/${project_number}/locations/global/workloadIdentityPools/${POOL_ID}"
# plan: boxp/arch のどのワークフローからでも（読取専用）
plan_member="principalSet://iam.googleapis.com/${pool_name}/attribute.repository_id/${GITHUB_REPOSITORY_ID}"
# apply: main への push で動くワークフローだけ。subject（repo:boxp/arch:ref:refs/heads/main）は
# main 上の workflow_dispatch / schedule でも同じになるため、event_name と ref の組（push:refs/heads/main）で絞る。
apply_member="principalSet://iam.googleapis.com/${pool_name}/attribute.event_ref/push:refs/heads/main"
# 以前の版で付けた subject 単位の許可（main の push 以外も通る）が残っていれば外す
legacy_apply_member="principal://iam.googleapis.com/${pool_name}/subject/repo:${GITHUB_REPOSITORY}:ref:refs/heads/main"

log "GitHub Actions からの借用を許可します"
gcloud iam service-accounts add-iam-policy-binding "$plan_sa" --project "$PROJECT_ID" \
  --role roles/iam.workloadIdentityUser --member "$plan_member" --condition None >/dev/null
gcloud iam service-accounts add-iam-policy-binding "$apply_sa" --project "$PROJECT_ID" \
  --role roles/iam.workloadIdentityUser --member "$apply_member" --condition None >/dev/null
gcloud iam service-accounts remove-iam-policy-binding "$apply_sa" --project "$PROJECT_ID" \
  --role roles/iam.workloadIdentityUser --member "$legacy_apply_member" --all >/dev/null 2>&1 || true

# 基盤プロジェクト自身への権限: Longhorn 試験（BOXP-892 CD-01）の範囲だけをここで直接付ける。
# grant-project.sh は boxp-longhorn-drive を CD-01 のため拒否するので、ここからは呼ばない。
# 他のプロジェクトは grant-project.sh で、そのプロジェクトに必要な役割を付ける。
grant_host() {
  gcloud projects add-iam-policy-binding "$PROJECT_ID" \
    --member "serviceAccount:$1" --role "$2" --condition None >/dev/null
  log "  $1 に $2（$PROJECT_ID だけ）"
}
log "プロジェクト $PROJECT_ID に試験範囲の権限を付けます"
grant_host "$plan_sa" roles/viewer
grant_host "$apply_sa" roles/viewer
grant_host "$apply_sa" roles/serviceusage.serviceUsageAdmin

cat <<EOF

完了しました。次の 4 行（秘密ではありません）を作業担当に返してください。
project_id: ${PROJECT_ID}
project_number: ${project_number}
workload_identity_provider: ${pool_name}/providers/${PROVIDER_ID}
service_accounts: ${plan_sa} / ${apply_sa}
EOF
