# ランダムな秘密トークンの生成
resource "random_password" "tunnel_secret" {
  length  = 64
  special = false

  # BOXP-1014 (INC-10): 露出の可能性がある tunnel token の交換。値を変えると
  # tunnel_secret がその場で更新され（tunnel ID・DNS は不変）、SSM の token も
  # 新しくなる。
  keepers = {
    rotation = "BOXP-1014"
  }
}

resource "cloudflare_zero_trust_tunnel_cloudflared" "kubernetes_dashboard_tunnel" {
  account_id    = var.account_id
  name          = "cloudflare kubernetes-dashboard tunnel"
  tunnel_secret = base64sha256(random_password.tunnel_secret.result)
}

# Creates the configuration for the tunnel.
resource "cloudflare_zero_trust_tunnel_cloudflared_config" "kubernetes_dashboard_tunnel" {
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.kubernetes_dashboard_tunnel.id
  account_id = var.account_id
  config = {
    ingress = [
      {
        hostname = cloudflare_dns_record.kubernetes_dashboard.name
        service  = "https://kubernetes-dashboard-lb.kube-dashboard:443"
      },
      {
        service = "http_status:404"
      },
    ]

  }
}


data "cloudflare_zero_trust_tunnel_cloudflared_token" "kubernetes_dashboard_tunnel" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.kubernetes_dashboard_tunnel.id
}
resource "aws_ssm_parameter" "kubernetes_dashboard_tunnel_token" {
  name        = "kubernetes-dashboard-tunnel-token"
  description = "for kubernetes-dashboard tunnel token"
  type        = "SecureString"
  value       = sensitive(data.cloudflare_zero_trust_tunnel_cloudflared_token.kubernetes_dashboard_tunnel.token)
}
