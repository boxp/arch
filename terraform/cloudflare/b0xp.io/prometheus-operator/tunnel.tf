# ランダムな秘密トークンの生成
# BOXP-1014 (INC-10): 露出の可能性がある tunnel token の交換。以前は手で入れた
# SSM `prometheus-operator-tunnel-secret` を読んでいたが、交換のため Terraform
# 生成の乱数へ切り替える（tunnel ID・DNS は不変、tunnel_secret はその場で更新）。
# 旧 SSM パラメータは Terraform 管理外のため残るが、どこからも参照されない。
resource "random_password" "tunnel_secret" {
  length  = 64
  special = false

  keepers = {
    rotation = "BOXP-1014"
  }
}

resource "cloudflare_zero_trust_tunnel_cloudflared" "prometheus_operator_tunnel" {
  account_id    = var.account_id
  name          = "cloudflare prometheus-operator tunnel"
  tunnel_secret = base64sha256(random_password.tunnel_secret.result)
}

# Creates the configuration for the tunnel.
resource "cloudflare_zero_trust_tunnel_cloudflared_config" "prometheus_operator_tunnel" {
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.prometheus_operator_tunnel.id
  account_id = var.account_id
  config = {
    ingress = [
      {
        hostname = cloudflare_dns_record.grafana.name
        service  = "http://grafana.monitoring.svc.cluster.local:3000"
      },
      {
        hostname = cloudflare_dns_record.prometheus_web.name
        service  = "http://prometheus-k8s:9090"
      },
      {
        hostname = cloudflare_dns_record.alertmanager.name
        service  = "http://alertmanager-main.monitoring.svc.cluster.local:9093"
      },
      {
        service = "http_status:404"
      },
    ]

  }
}


data "cloudflare_zero_trust_tunnel_cloudflared_token" "prometheus_operator_tunnel" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.prometheus_operator_tunnel.id
}
resource "aws_ssm_parameter" "prometheus_operator_tunnel_token" {
  name        = "prometheus-operator-tunnel-token"
  description = "for prometheus-operator tunnel token"
  type        = "SecureString"
  value       = sensitive(data.cloudflare_zero_trust_tunnel_cloudflared_token.prometheus_operator_tunnel.token)
}
