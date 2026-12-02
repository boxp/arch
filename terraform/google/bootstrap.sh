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
# - 借用の条件: plan 用 SA は boxp/arch のどのワークフローからでも。apply 用 SA は
#   .github/workflows/apply.yaml が main への push で動いたときだけ（BOXP-902。owner を付ける前提）。
# - プロジェクトへの権限はここでは付けない。基盤・boxp-longhorn-drive を含む全プロジェクトに
#   grant-project.sh で plan=roles/viewer / apply=roles/owner を付ける（BOXP-902）。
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
POOL_ID="github-actions"
PROVIDER_ID="boxp-arch"
PLAN_SA_ID="tfaction-plan"
APPLY_SA_ID="tfaction-apply"
# boxp/arch と boxp の不変 ID（名前の付け替えで別リポジトリが同名になっても通さない）
GITHUB_REPOSITORY_ID="755165769"
GITHUB_REPOSITORY_OWNER_ID="1819576"
# apply 用 SA を借りられる唯一の経路（BOXP-902）。main への push で動いた apply.yaml のジョブだけが
# "trusted" になる。main の workflow_dispatch / schedule、main push で動く他のワークフロー
# （apply-ansible.yml など）、PR・他ブランチは "untrusted"。job_workflow_ref はジョブ定義のファイルと ref。
# 名前（boxp/arch）を含むが、Provider の attribute condition で不変 ID も照合しているので、
# 改名後の別リポジトリは通らない（改名すると apply が止まる側に倒れる）。grant-project.sh はこの式を照合する。
APPLY_WORKFLOW_REF="boxp/arch/.github/workflows/apply.yaml@refs/heads/main"
TF_APPLY_EXPR="(assertion.event_name == 'push' && assertion.ref == 'refs/heads/main' && assertion.job_workflow_ref == '${APPLY_WORKFLOW_REF}') ? 'trusted' : 'untrusted'"

log() { printf '[bootstrap] %s\n' "$*" >&2; }
die() {
  printf '[bootstrap] 停止: %s\n' "$*" >&2
  exit 1
}

# 作成直後のプロジェクトでは、作成者の owner 権限や API 有効化が全体に届くまで数分かかり、
# その間 IAM 系の作成が IAM_PERMISSION_DENIED になる（Google の案内では通常 2 分、最大 7 分程度）。
# 権限拒否のときだけ、実行中のアカウントの役割を基盤プロジェクトの IAM ポリシーで確かめて切り分ける:
# - owner / iam.workloadIdentityPoolAdmin がある → 反映待ち。間隔を空けて再試行する（権限は足さない）
# - どちらもない → 実際の権限不足。何も足さずに止め、必要な最小の操作を表示する
# 待つ上限は BOOTSTRAP_IAM_WAIT_SECONDS（既定 600 秒）、間隔は BOOTSTRAP_IAM_RETRY_INTERVAL（既定 30 秒）。
IAM_WAIT_SECONDS="${BOOTSTRAP_IAM_WAIT_SECONDS:-600}"
IAM_RETRY_INTERVAL="${BOOTSTRAP_IAM_RETRY_INTERVAL:-30}"

active_account() { gcloud config get-value account 2>/dev/null || true; }

# 実行中のアカウントに直接付いている基盤プロジェクトの役割（読めなければ空）
account_roles() {
  local acct="$1"
  [[ -n "$acct" ]] || return 0
  gcloud projects get-iam-policy "$HOST_PROJECT" \
    --flatten='bindings[].members' \
    --filter="bindings.members:${acct}" \
    --format='value(bindings.role)' 2>/dev/null || true
}

# 権限拒否を、反映待ち（wait）・実際の不足（lack）・読めない（unknown）に分ける
classify_denied() {
  local roles="$1"
  if [[ -z "$roles" ]]; then
    printf 'unknown'
  elif grep -qxE 'roles/owner|roles/iam\.workloadIdentityPoolAdmin' <<<"$roles"; then
    printf 'wait'
  else
    printf 'lack'
  fi
}

# IAM 系の作成・付与を、権限拒否のときだけ反映待ちとして再試行する
run_iam() {
  local what="$1"
  shift
  local waited=0 err rc acct roles kind
  err="$(mktemp)"
  while :; do
    rc=0
    "$@" 2>"$err" || rc=$?
    if ((rc == 0)); then
      rm -f "$err"
      return 0
    fi
    if ! grep -qE 'PERMISSION_DENIED|Permission .* denied|does not have permission' "$err"; then
      cat "$err" >&2
      rm -f "$err"
      die "$what に失敗しました（権限拒否ではないエラー。上の表示を確認してください）"
    fi
    acct="$(active_account)"
    roles="$(account_roles "$acct")"
    kind="$(classify_denied "$roles")"
    if [[ "$kind" == lack ]]; then
      cat "$err" >&2
      rm -f "$err"
      log "診断: 実行中のアカウント ${acct:-（不明）} に $HOST_PROJECT で直接付いている役割: $(tr '\n' ' ' <<<"$roles")"
      die "$what: 実際の権限不足です（owner / iam.workloadIdentityPoolAdmin がありません）。$HOST_PROJECT を作ったアカウントで gcloud auth login してから同じコマンドを再実行してください。スクリプトは権限を足しません"
    fi
    if ((waited >= IAM_WAIT_SECONDS)); then
      cat "$err" >&2
      rm -f "$err"
      log "診断: アカウント ${acct:-（不明）}、$HOST_PROJECT での直接の役割: $(tr '\n' ' ' <<<"${roles:-（読めません）}")"
      die "$what: ${IAM_WAIT_SECONDS} 秒待っても権限拒否が続きました。数分おいて同じコマンドを再実行してください（作成済みのものは作り直しません）"
    fi
    if [[ "$kind" == wait ]]; then
      log "$what: 権限拒否。${acct} は owner 等を持っているので作成直後の反映待ちとみて ${IAM_RETRY_INTERVAL} 秒後に再試行します（${waited}/${IAM_WAIT_SECONDS} 秒）"
    else
      log "$what: 権限拒否。IAM ポリシーをまだ読めないため反映待ちとみて ${IAM_RETRY_INTERVAL} 秒後に再試行します（${waited}/${IAM_WAIT_SECONDS} 秒）"
    fi
    sleep "$IAM_RETRY_INTERVAL"
    waited=$((waited + (IAM_RETRY_INTERVAL > 0 ? IAM_RETRY_INTERVAL : 1)))
  done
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
  run_iam "Workload Identity Pool の作成" gcloud iam workload-identity-pools create "$POOL_ID" \
    --project "$HOST_PROJECT" --location global \
    --display-name "GitHub Actions"
fi

attribute_mapping="google.subject=assertion.sub,attribute.repository=assertion.repository,attribute.repository_id=assertion.repository_id,attribute.ref=assertion.ref,attribute.event_ref=assertion.event_name + ':' + assertion.ref,attribute.tf_apply=${TF_APPLY_EXPR}"
attribute_condition="assertion.repository_id=='${GITHUB_REPOSITORY_ID}' && assertion.repository_owner_id=='${GITHUB_REPOSITORY_OWNER_ID}'"

if ! gcloud iam workload-identity-pools providers describe "$PROVIDER_ID" \
  --project "$HOST_PROJECT" --location global --workload-identity-pool "$POOL_ID" >/dev/null 2>&1; then
  log "OIDC Provider $PROVIDER_ID を作ります（boxp/arch だけ）"
  run_iam "OIDC Provider の作成" gcloud iam workload-identity-pools providers create-oidc "$PROVIDER_ID" \
    --project "$HOST_PROJECT" --location global --workload-identity-pool "$POOL_ID" \
    --display-name "boxp/arch" \
    --issuer-uri "https://token.actions.githubusercontent.com" \
    --attribute-mapping "$attribute_mapping" \
    --attribute-condition "$attribute_condition"
else
  run_iam "OIDC Provider の更新" gcloud iam workload-identity-pools providers update-oidc "$PROVIDER_ID" \
    --project "$HOST_PROJECT" --location global --workload-identity-pool "$POOL_ID" \
    --attribute-mapping "$attribute_mapping" \
    --attribute-condition "$attribute_condition" >/dev/null
fi

ensure_sa() {
  local id="$1" display="$2"
  local email="${id}@${HOST_PROJECT}.iam.gserviceaccount.com"
  if ! gcloud iam service-accounts describe "$email" --project "$HOST_PROJECT" >/dev/null 2>&1; then
    log "サービスアカウント $email を作ります"
    run_iam "サービスアカウント $id の作成" gcloud iam service-accounts create "$id" --project "$HOST_PROJECT" --display-name "$display" >/dev/null
  fi
  printf '%s' "$email"
}

plan_sa="$(ensure_sa "$PLAN_SA_ID" "tfaction plan (read only, all projects)")"
apply_sa="$(ensure_sa "$APPLY_SA_ID" "tfaction apply (granted per project)")"

pool_name="projects/${project_number}/locations/global/workloadIdentityPools/${POOL_ID}"
# plan: boxp/arch のどのワークフローからでも（読取専用）
plan_member="principalSet://iam.googleapis.com/${pool_name}/attribute.repository_id/${GITHUB_REPOSITORY_ID}"
# apply: main への push で動いた apply.yaml のジョブだけ（attribute.tf_apply。上の TF_APPLY_EXPR）。
apply_member="principalSet://iam.googleapis.com/${pool_name}/attribute.tf_apply/trusted"
# 旧条件（BOXP-892）。main push の全ワークフローが通るので、owner を付ける前に外す。
old_apply_member="principalSet://iam.googleapis.com/${pool_name}/attribute.event_ref/push:refs/heads/main"

log "GitHub Actions からの借用を許可します"
run_iam "plan SA の借用許可" gcloud iam service-accounts add-iam-policy-binding "$plan_sa" --project "$HOST_PROJECT" \
  --role roles/iam.workloadIdentityUser --member "$plan_member" --condition None >/dev/null
run_iam "apply SA の借用許可" gcloud iam service-accounts add-iam-policy-binding "$apply_sa" --project "$HOST_PROJECT" \
  --role roles/iam.workloadIdentityUser --member "$apply_member" --condition None >/dev/null
if gcloud iam service-accounts get-iam-policy "$apply_sa" --project "$HOST_PROJECT" \
  --flatten='bindings[].members' --format='value(bindings.members)' | grep -qxF "$old_apply_member"; then
  log "apply SA の旧借用条件（main push の全ワークフロー）を外します"
  run_iam "apply SA の旧借用条件の削除" gcloud iam service-accounts remove-iam-policy-binding "$apply_sa" --project "$HOST_PROJECT" \
    --role roles/iam.workloadIdentityUser --member "$old_apply_member" --condition None >/dev/null
fi

cat <<EOF

完了しました。次の 4 行（秘密ではありません）を作業担当に返してください。
project_id: ${HOST_PROJECT}
project_number: ${project_number}
workload_identity_provider: ${pool_name}/providers/${PROVIDER_ID}
service_accounts: ${plan_sa} / ${apply_sa}

続けて bash grant-project.sh --all で全プロジェクトに plan=roles/viewer / apply=roles/owner を付けて読み戻します。
EOF
