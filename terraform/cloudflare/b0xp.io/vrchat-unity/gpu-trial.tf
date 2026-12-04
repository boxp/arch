# BOXP-920 CD-10: golyat-3 の隔離 Unity（lolice argoproj/vrchat-unity-gpu-trial）の、本人限定の一時入口。
#
# - 既存の vrchat-unity（vrchat-unity.b0xp.io）の tunnel・Access・DNS・token は変えない。
#   別の hostname・tunnel・Access application・token を足すだけ（plan は追加だけになること）。
# - 方式は既存と同じ: include は Owner の email、require で GitHub IdP、tunnel 側でも Access JWT を検証。
# - 試験が終わったらこのファイルごと消す（仕様: Obsidian Projects/vrchat-avatar-on-lolice/gpu-trial-spec.md §6）。
locals {
  vrchat_unity_gpu_trial_hostname = "vrchat-unity-gpu-trial.b0xp.io"
}

resource "cloudflare_zero_trust_access_policy" "vrchat_unity_gpu_trial_owner" {
  account_id = var.account_id
  name       = "policy for ${local.vrchat_unity_gpu_trial_hostname} (owner via GitHub)"
  decision   = "allow"
  include = [
    for email in local.vrchat_unity_owner_emails : {
      email = { email = email }
    }
  ]
  require = [{
    login_method = {
      id = local.github_idp_id
    }
  }]
}

resource "cloudflare_zero_trust_access_application" "vrchat_unity_gpu_trial" {
  zone_id                     = var.zone_id
  name                        = "Access application for ${local.vrchat_unity_gpu_trial_hostname}"
  domain                      = local.vrchat_unity_gpu_trial_hostname
  type                        = "self_hosted"
  session_duration            = "4h"
  allow_authenticate_via_warp = false
  allowed_idps                = [local.github_idp_id]
  auto_redirect_to_identity   = true
  enable_binding_cookie       = false
  http_only_cookie_attribute  = true
  same_site_cookie_attribute  = "lax"
  app_launcher_visible        = false
  policies                    = [{ id = cloudflare_zero_trust_access_policy.vrchat_unity_gpu_trial_owner.id }]
}

resource "random_password" "gpu_trial_tunnel_secret" {
  length = 64
}

resource "cloudflare_zero_trust_tunnel_cloudflared" "vrchat_unity_gpu_trial" {
  account_id    = var.account_id
  name          = "cloudflare vrchat-unity-gpu-trial tunnel"
  config_src    = "cloudflare"
  tunnel_secret = sensitive(base64sha256(random_password.gpu_trial_tunnel_secret.result))
}

resource "cloudflare_zero_trust_tunnel_cloudflared_config" "vrchat_unity_gpu_trial" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.vrchat_unity_gpu_trial.id

  config = {
    ingress = [
      {
        # Access JWT（署名・issuer・この application の AUD）を検証し、Access を通っていない要求を拒否する。
        # 6080 は隔離 Unity の noVNC（操作可）。lolice 側ができるまでは 502 になる。
        hostname = local.vrchat_unity_gpu_trial_hostname
        service  = "http://novnc.vrchat-unity-gpu-trial.svc.cluster.local:6080"
        origin_request = {
          access = {
            required  = true
            team_name = local.zero_trust_team_name
            aud_tag   = [cloudflare_zero_trust_access_application.vrchat_unity_gpu_trial.aud]
          }
        }
      },
      {
        service = "http_status:404"
      }
    ]
  }
}

data "cloudflare_zero_trust_tunnel_cloudflared_token" "vrchat_unity_gpu_trial" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.vrchat_unity_gpu_trial.id
}

resource "aws_ssm_parameter" "vrchat_unity_gpu_trial_tunnel_token" {
  name        = "vrchat-unity-gpu-trial-tunnel-token"
  description = "for vrchat-unity-gpu-trial tunnel token (BOXP-920, temporary)"
  type        = "SecureString"
  value       = sensitive(data.cloudflare_zero_trust_tunnel_cloudflared_token.vrchat_unity_gpu_trial.token)
}

# Access application と JWT 検証付きの tunnel ingress ができてから DNS を作る。
resource "cloudflare_dns_record" "vrchat_unity_gpu_trial" {
  zone_id = var.zone_id
  name    = local.vrchat_unity_gpu_trial_hostname
  content = "${cloudflare_zero_trust_tunnel_cloudflared.vrchat_unity_gpu_trial.id}.cfargotunnel.com"
  type    = "CNAME"
  ttl     = 1
  proxied = true

  depends_on = [
    cloudflare_zero_trust_access_application.vrchat_unity_gpu_trial,
    cloudflare_zero_trust_tunnel_cloudflared_config.vrchat_unity_gpu_trial,
  ]
}
