# Token rotation configuration
removed {
  from = cloudflare_access_policy.bastion
  lifecycle {
    destroy = false
  }
}

resource "time_rotating" "token_rotation" {
  rotation_days = 90
}

# Access application for bastion SSH
resource "cloudflare_zero_trust_access_application" "bastion" {
  zone_id                   = var.zone_id
  name                      = "Bastion SSH Access"
  domain                    = "bastion.b0xp.io"
  type                      = "ssh"
  session_duration          = "24h"
  policies                  = [{ id = cloudflare_zero_trust_access_policy.bastion.id }]
  service_auth_401_redirect = false
}

# Service token for GitHub Actions
resource "cloudflare_zero_trust_access_service_token" "github_actions" {
  account_id = var.account_id
  name       = "GitHub Actions - Ansible Bastion"

  lifecycle {
    create_before_destroy = true
    replace_triggered_by = [
      time_rotating.token_rotation.id
    ]
  }
}

# BOXP-1014 (INC-10) 段階1: 過去の公開 plan 成果物に値が出ていた service token を交換する。
# 利用側(ansible 系 workflow)は SSM の ID と secret を別々に読むため、その場で作り直すと
# 切替中に新旧が混ざったペアを読み得る。そこで新 token を並べて作り、policy で新旧両方を
# 許可し、新 token は1つの JSON パラメータ(bastion-cf-access-credentials)へ入れる(ssm.tf)。
# 段階2で workflow をその JSON の1回読み取りへ切り替え、段階3で旧 token と旧 SSM を削除する。
resource "cloudflare_zero_trust_access_service_token" "github_actions_rotated" {
  account_id = var.account_id
  name       = "GitHub Actions - Ansible Bastion (BOXP-1014)"

  lifecycle {
    create_before_destroy = true
    replace_triggered_by = [
      time_rotating.token_rotation.id
    ]
  }
}

# Access policy allowing service token authentication
resource "cloudflare_zero_trust_access_policy" "bastion" {
  account_id = var.account_id
  name       = "GitHub Actions access policy for bastion"
  decision   = "non_identity"
  # 段階1・2の間は旧 token(旧 SSM 2件の読み手)と新 token(JSON の読み手)の両方を許可する。
  include = [
    {
      service_token = {
        token_id = cloudflare_zero_trust_access_service_token.github_actions.id
      }
    },
    {
      service_token = {
        token_id = cloudflare_zero_trust_access_service_token.github_actions_rotated.id
      }
    }
  ]
}
