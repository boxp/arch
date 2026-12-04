resource "random_password" "tunnel_secret" {
  length = 64

  # BOXP-1014 (INC-10): 露出の可能性がある tunnel token の交換。値を変えると
  # argocd・argocd-api の両 tunnel の tunnel_secret がその場で更新され
  # （tunnel ID・DNS は不変）、SSM の token も新しくなる。
  keepers = {
    rotation = "BOXP-1014"
  }
}

resource "cloudflare_zero_trust_tunnel_cloudflared" "argocd_tunnel" {
  account_id    = var.account_id
  name          = "cloudflare argocd tunnel"
  tunnel_secret = sensitive(base64sha256(random_password.tunnel_secret.result))
}

# Creates the configuration for the tunnel.
resource "cloudflare_zero_trust_tunnel_cloudflared_config" "argocd_tunnel" {
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.argocd_tunnel.id
  account_id = var.account_id
  config = {
    ingress = [
      {
        hostname = cloudflare_dns_record.argocd.name
        service  = "http://argocd-server:80"
      },
      {
        service = "http_status:404"
      },
    ]

  }
}


data "cloudflare_zero_trust_tunnel_cloudflared_token" "argocd_tunnel" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.argocd_tunnel.id
}

data "cloudflare_zero_trust_tunnel_cloudflared_token" "argocd_api_tunnel" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.argocd_api_tunnel.id
}
resource "aws_ssm_parameter" "argocd_tunnel_token" {
  name        = "argocd-tunnel-token"
  description = "for argocd tunnel token"
  type        = "SecureString"
  value       = sensitive(data.cloudflare_zero_trust_tunnel_cloudflared_token.argocd_tunnel.token)
}

# API用のトンネルを作成
resource "cloudflare_zero_trust_tunnel_cloudflared" "argocd_api_tunnel" {
  account_id    = var.account_id
  name          = "cloudflare argocd-api tunnel"
  tunnel_secret = sensitive(base64sha256(random_password.tunnel_secret.result))
}

# API用トンネル設定
resource "cloudflare_zero_trust_tunnel_cloudflared_config" "argocd_api_tunnel" {
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.argocd_api_tunnel.id
  account_id = var.account_id
  config = {
    ingress = [
      {
        hostname = cloudflare_dns_record.argocd_api.name
        service  = "http://argocd-server.argocd.svc.cluster.local:80"
      },
      {
        service = "http_status:404"
      },
    ]

  }
}

# API用トンネルトークンをSSMに保存
resource "aws_ssm_parameter" "argocd_api_tunnel_token" {
  name        = "argocd-api-tunnel-token"
  description = "for argocd-api tunnel token"
  type        = "SecureString"
  value       = sensitive(data.cloudflare_zero_trust_tunnel_cloudflared_token.argocd_api_tunnel.token)
}
