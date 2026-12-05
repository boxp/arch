# Creates an Access application to control who can connect.
removed {
  from = cloudflare_access_policy.argocd_policy
  lifecycle {
    destroy = false
  }
}

removed {
  from = cloudflare_access_policy.argocd_api_policy
  lifecycle {
    destroy = false
  }
}

resource "cloudflare_zero_trust_access_application" "argocd" {
  zone_id          = var.zone_id
  name             = "Access application for argocd.b0xp.io"
  domain           = "argocd.b0xp.io"
  session_duration = "24h"
  type             = "self_hosted"
  policies         = [{ id = cloudflare_zero_trust_access_policy.argocd_policy.id }]
}

data "cloudflare_zero_trust_access_identity_providers" "all" {
  account_id = var.account_id
}

locals {
  github_idp_id = [
    for p in data.cloudflare_zero_trust_access_identity_providers.all.result :
    p.id if p.type == "github"
  ][0]
}

# Creates an Access policy for the application.
resource "cloudflare_zero_trust_access_policy" "argocd_policy" {
  account_id = var.account_id
  name       = "policy for argocd.b0xp.io"
  decision   = "allow"
  include = [{
    login_method = {
      id = local.github_idp_id
    }
  }]
}

# トークンローテーション設定
resource "time_rotating" "token_rotation" {
  rotation_days = 90
}

# API用のアクセスアプリケーション
resource "cloudflare_zero_trust_access_application" "argocd_api" {
  zone_id          = var.zone_id
  name             = "Access application for argocd-api.b0xp.io"
  domain           = "argocd-api.b0xp.io"
  session_duration = "24h"
  type             = "self_hosted"
  policies         = [{ id = cloudflare_zero_trust_access_policy.argocd_api_policy.id }]
}

# GitHub Action用のサービストークン
resource "cloudflare_zero_trust_access_service_token" "github_action_token" {
  account_id = var.account_id
  name       = "GitHub Action - ArgoCD API"

  # BOXP-1014 (INC-10): 過去の公開 plan 成果物に値が出ていた client_secret をその場で交換する。
  # client_id は変えない。lolice の必須CI(argocd-prune-guard・argocd-diff)は GitHub repo secret
  # ARGOCD_API_TOKEN_SECRET に複写した値で読むため、旧 secret を下の期限まで受け付けて
  # その間に本人が repo secret を SSM の新値へ更新する。更新を確かめたら期限を過去へ縮めて旧 secret を即失効させる。
  # 2026-12-05: 本人が repo secret を更新済み(02:35Z)、prune-guard が新しい repo secret で Cloudflare 経由の読み取りに成功(02:36Z)。
  # apply の失敗を避けるため過去ではなく近い将来の時刻にし、旧 secret はこの時刻で失効する。
  client_secret_version             = 2
  previous_client_secret_expires_at = "2026-12-05T12:00:00Z"

  # トークンローテーション設定
  lifecycle {
    create_before_destroy = true
    replace_triggered_by = [
      time_rotating.token_rotation.id
    ]
  }
}

# サービストークンによるアクセスを許可するポリシー
resource "cloudflare_zero_trust_access_policy" "argocd_api_policy" {
  account_id = var.account_id
  name       = "GitHub Actions access policy for argocd-api.b0xp.io"
  decision   = "non_identity"
  include = [{
    service_token = {
      token_id = cloudflare_zero_trust_access_service_token.github_action_token.id
    }
  }]
}

# トークンIDをSSMに保存
resource "aws_ssm_parameter" "github_action_token" {
  name        = "argocd-api-github-action-token"
  description = "for GitHub Action to access ArgoCD API"
  type        = "SecureString"
  value       = sensitive(cloudflare_zero_trust_access_service_token.github_action_token.client_id)
}

# トークンシークレットをSSMに保存
resource "aws_ssm_parameter" "github_action_secret" {
  name        = "argocd-api-github-action-secret"
  description = "for GitHub Action to access ArgoCD API"
  type        = "SecureString"
  value       = sensitive(cloudflare_zero_trust_access_service_token.github_action_token.client_secret)
}
