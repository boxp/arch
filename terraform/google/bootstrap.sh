#!/usr/bin/env bash
# BOXP-892 TD-04: boxp/arch の GitHub Actions（tfaction）が使う Google Cloud の共通基盤を、
# 用途中立な基盤プロジェクト（既定 boxp-terraform-ci）に置く一度きりの準備。
#
# - 本人が Google Cloud Shell（ブラウザだけで使える、gcloud 入り）で 1 回実行する。
# - 何度実行しても同じ結果になる（既にあるものは作らない）。途中で止まっても再実行してよい。
# - 作るもの:
#   - 基盤プロジェクト（無ければ作る。請求先は紐づけない。WIF / IAM / SA は課金なしで使える）
#   - Workload Identity Pool / OIDC Provider（boxp/arch の不変 ID だけを受け付ける）
#   - 共通のサービスアカウント 2 つ（tfaction-plan / tfaction-apply。全プロジェクトでこの 1 ペアを使う）
# - 権限: 基盤プロジェクト自身には付けない（Terraform で管理するリソースを置かない）。
#   boxp-longhorn-drive にだけ、Longhorn 試験の範囲（plan=viewer、apply=viewer+serviceUsageAdmin。CD-01）を付ける。
#   他のプロジェクトは grant-project.sh で付ける。
# - 作らない・触らないもの: 鍵ファイル・トークン、請求先の紐づけ・変更・解除、組織、
#   旧ペア（boxp-longhorn-drive 内の tfaction-plan / tfaction-apply と WIF。新経路の確認まで残す）。
# - 出力は秘密ではない（プロジェクト番号・Provider 名・サービスアカウントのメール）。
#
# 使い方: bash bootstrap.sh [HOST_PROJECT_ID]
#   HOST_PROJECT_ID の既定は boxp-terraform-ci。プロジェクト ID は全世界で一意なので、
#   「既に使われている」と出たら別の中立名（例 boxp-terraform-ci-2）を渡して再実行する。
set -euo pipefail

HOST_PROJECT="${1:-boxp-terraform-ci}"
HOST_PROJECT_NAME="Terraform CI"
LONGHORN_PROJECT="boxp-longhorn-drive"
POOL_ID="github-actions"
PROVIDER_ID="boxp-arch"
PLAN_SA_ID="tfaction-plan"
APPLY_SA_ID="tfaction-apply"
# boxp/arch と boxp の不変 ID（名前の付け替えで別リポジトリが同名になっても通さない）
GITHUB_REPOSITORY_ID="755165769"
GITHUB_REPOSITORY_OWNER_ID="1819576"

log() { printf '[bootstrap] %s\n' "$*" >&2; }
die() {
  printf '[bootstrap] 停止: %s\n' "$*" >&2
  exit 1
}

command -v gcloud >/dev/null || die "gcloud がありません（Google Cloud Shell で実行してください）"

case "$HOST_PROJECT" in
  *longhorn*) die "基盤プロジェクトは用途中立な名前にしてください（$HOST_PROJECT）" ;;
esac

project_number="$(gcloud projects describe "$HOST_PROJECT" --format='value(projectNumber)' 2>/dev/null || true)"
if [[ -z "$project_number" ]]; then
  log "基盤プロジェクト $HOST_PROJECT を作ります（請求先は紐づけません）"
  gcloud projects create "$HOST_PROJECT" --name "$HOST_PROJECT_NAME" ||
    die "$HOST_PROJECT を作れませんでした（ID が既に使われている場合は別の中立名を引数に渡して再実行）"
  project_number="$(gcloud projects describe "$HOST_PROJECT" --format='value(projectNumber)')"
fi
[[ -n "$project_number" ]] || die "$HOST_PROJECT のプロジェクト番号を読めません"
log "基盤プロジェクト $HOST_PROJECT (number=$project_number) を使います"

# WIF・SA の借用と、CI からの API 呼び出しの割り当て先（SA の所属プロジェクト）に要る API。どれも課金なしで有効化できる。
log "WIF と Terraform の読取に要る API を有効化します"
gcloud services enable \
  iam.googleapis.com \
  iamcredentials.googleapis.com \
  sts.googleapis.com \
  cloudresourcemanager.googleapis.com \
  serviceusage.googleapis.com \
  cloudbilling.googleapis.com \
  --project "$HOST_PROJECT"

if ! gcloud iam workload-identity-pools describe "$POOL_ID" \
  --project "$HOST_PROJECT" --location global >/dev/null 2>&1; then
  log "Workload Identity Pool $POOL_ID を作ります"
  gcloud iam workload-identity-pools create "$POOL_ID" \
    --project "$HOST_PROJECT" --location global \
    --display-name "GitHub Actions"
fi

attribute_mapping="google.subject=assertion.sub,attribute.repository=assertion.repository,attribute.repository_id=assertion.repository_id,attribute.ref=assertion.ref,attribute.event_ref=assertion.event_name + ':' + assertion.ref"
attribute_condition="assertion.repository_id=='${GITHUB_REPOSITORY_ID}' && assertion.repository_owner_id=='${GITHUB_REPOSITORY_OWNER_ID}'"

if ! gcloud iam workload-identity-pools providers describe "$PROVIDER_ID" \
  --project "$HOST_PROJECT" --location global --workload-identity-pool "$POOL_ID" >/dev/null 2>&1; then
  log "OIDC Provider $PROVIDER_ID を作ります（boxp/arch だけ）"
  gcloud iam workload-identity-pools providers create-oidc "$PROVIDER_ID" \
    --project "$HOST_PROJECT" --location global --workload-identity-pool "$POOL_ID" \
    --display-name "boxp/arch" \
    --issuer-uri "https://token.actions.githubusercontent.com" \
    --attribute-mapping "$attribute_mapping" \
    --attribute-condition "$attribute_condition"
else
  gcloud iam workload-identity-pools providers update-oidc "$PROVIDER_ID" \
    --project "$HOST_PROJECT" --location global --workload-identity-pool "$POOL_ID" \
    --attribute-mapping "$attribute_mapping" \
    --attribute-condition "$attribute_condition" >/dev/null
fi

ensure_sa() {
  local id="$1" display="$2"
  local email="${id}@${HOST_PROJECT}.iam.gserviceaccount.com"
  if ! gcloud iam service-accounts describe "$email" --project "$HOST_PROJECT" >/dev/null 2>&1; then
    log "サービスアカウント $email を作ります"
    gcloud iam service-accounts create "$id" --project "$HOST_PROJECT" --display-name "$display"
  fi
  printf '%s' "$email"
}

plan_sa="$(ensure_sa "$PLAN_SA_ID" "tfaction plan (read only, all projects)")"
apply_sa="$(ensure_sa "$APPLY_SA_ID" "tfaction apply (granted per project)")"

pool_name="projects/${project_number}/locations/global/workloadIdentityPools/${POOL_ID}"
# plan: boxp/arch のどのワークフローからでも（読取専用）
plan_member="principalSet://iam.googleapis.com/${pool_name}/attribute.repository_id/${GITHUB_REPOSITORY_ID}"
# apply: main への push で動くワークフローだけ。subject は main 上の workflow_dispatch / schedule でも
# 同じになるため、event_name と ref の組（push:refs/heads/main）で絞る。
apply_member="principalSet://iam.googleapis.com/${pool_name}/attribute.event_ref/push:refs/heads/main"

log "GitHub Actions からの借用を許可します"
gcloud iam service-accounts add-iam-policy-binding "$plan_sa" --project "$HOST_PROJECT" \
  --role roles/iam.workloadIdentityUser --member "$plan_member" --condition None >/dev/null
gcloud iam service-accounts add-iam-policy-binding "$apply_sa" --project "$HOST_PROJECT" \
  --role roles/iam.workloadIdentityUser --member "$apply_member" --condition None >/dev/null

# Longhorn 試験のプロジェクトにだけ、CD-01 の範囲で新ペアの権限を付ける（旧ペアの権限はそのまま残す）。
# grant-project.sh は boxp-longhorn-drive を CD-01 のため拒否するので、ここで直接付ける。
grant_longhorn() {
  gcloud projects add-iam-policy-binding "$LONGHORN_PROJECT" \
    --member "serviceAccount:$1" --role "$2" --condition None >/dev/null
  log "  $1 に $2（$LONGHORN_PROJECT だけ）"
}
if gcloud projects describe "$LONGHORN_PROJECT" --format='value(projectId)' >/dev/null 2>&1; then
  log "プロジェクト $LONGHORN_PROJECT に試験範囲の権限を付けます（請求先には触れません）"
  grant_longhorn "$plan_sa" roles/viewer
  grant_longhorn "$apply_sa" roles/viewer
  grant_longhorn "$apply_sa" roles/serviceusage.serviceUsageAdmin
else
  die "$LONGHORN_PROJECT を読めません（Longhorn の取り込み済み設定を新ペアで扱えないため止めます）"
fi

cat <<EOF

完了しました。次の 4 行（秘密ではありません）を作業担当に返してください。
project_id: ${HOST_PROJECT}
project_number: ${project_number}
workload_identity_provider: ${pool_name}/providers/${PROVIDER_ID}
service_accounts: ${plan_sa} / ${apply_sa}
EOF
