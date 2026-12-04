# BOXP-865: lolice argoproj/vrchat-unity の cloudflared が使う専用 tunnel。
# 既存の stable-diffusion tunnel には相乗りしない（購入素材と VRChat のログイン
# セッションを扱う画面なので、入口と token を分ける）。
resource "random_password" "tunnel_secret" {
  length = 64

  # BOXP-1014 (INC-10): 露出の可能性がある tunnel token の交換。値を変えると
  # tunnel_secret がその場で更新され（tunnel ID・DNS は不変）、SSM の token も
  # 新しくなる。
  keepers = {
    rotation = "BOXP-1014"
  }
}

resource "cloudflare_zero_trust_tunnel_cloudflared" "vrchat_unity" {
  account_id    = var.account_id
  name          = "cloudflare vrchat-unity tunnel"
  config_src    = "cloudflare"
  tunnel_secret = sensitive(base64sha256(random_password.tunnel_secret.result))
}

resource "cloudflare_zero_trust_tunnel_cloudflared_config" "vrchat_unity" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.vrchat_unity.id

  config = {
    ingress = [
      {
        # cloudflared でも Access JWT（署名・issuer・この application の AUD）を
        # 検証し、Access を通っていない要求を拒否する。
        # 6080 は noVNC（websockify）。Deployment が replicas 0 の間は 502 になる。
        hostname = local.vrchat_unity_hostname
        service  = "http://novnc.vrchat-unity.svc.cluster.local:6080"
        origin_request = {
          access = {
            required  = true
            team_name = local.zero_trust_team_name
            aud_tag   = [cloudflare_zero_trust_access_application.vrchat_unity.aud]
          }
        }
      },
      {
        service = "http_status:404"
      }
    ]
  }
}

data "cloudflare_zero_trust_tunnel_cloudflared_token" "vrchat_unity" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.vrchat_unity.id
}

resource "aws_ssm_parameter" "vrchat_unity_tunnel_token" {
  name        = "vrchat-unity-tunnel-token"
  description = "for vrchat-unity tunnel token (BOXP-865)"
  type        = "SecureString"
  value       = sensitive(data.cloudflare_zero_trust_tunnel_cloudflared_token.vrchat_unity.token)
}
