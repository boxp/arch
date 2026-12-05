resource "random_password" "tunnel_secret" {
  length = 64

  # BOXP-1014 (INC-10): 露出の可能性がある tunnel token の交換。値を変えると
  # tunnel_secret がその場で更新され（tunnel ID・DNS は不変）、SSM の token も新しくなる。
  keepers = {
    rotation = "BOXP-1014"
  }
}

resource "cloudflare_zero_trust_tunnel_cloudflared" "hermes_agent_tunnel" {
  account_id    = var.account_id
  name          = "cloudflare hermes-agent tunnel"
  tunnel_secret = sensitive(base64sha256(random_password.tunnel_secret.result))
}

# Creates the configuration for the tunnel.
resource "cloudflare_zero_trust_tunnel_cloudflared_config" "hermes_agent_tunnel" {
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.hermes_agent_tunnel.id
  account_id = var.account_id
  config = {
    ingress = [
      {
        hostname = cloudflare_dns_record.hermes_agent.name
        service  = "http://127.0.0.1:9119"
        origin_request = {
          http_host_header = "127.0.0.1:9119"
        }
      },
      {
        service = "http_status:404"
      },
    ]

  }
}


data "cloudflare_zero_trust_tunnel_cloudflared_token" "hermes_agent_tunnel" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.hermes_agent_tunnel.id
}
resource "aws_ssm_parameter" "hermes_agent_tunnel_token" {
  name        = "hermes-agent-tunnel-token"
  description = "for hermes-agent tunnel token"
  type        = "SecureString"
  value       = sensitive(data.cloudflare_zero_trust_tunnel_cloudflared_token.hermes_agent_tunnel.token)
}
