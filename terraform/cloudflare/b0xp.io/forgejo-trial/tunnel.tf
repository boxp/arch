resource "random_password" "tunnel_secret" {
  length = 64
}

resource "cloudflare_zero_trust_tunnel_cloudflared" "forgejo_trial" {
  account_id    = var.account_id
  name          = "cloudflare forgejo-trial tunnel"
  config_src    = "cloudflare"
  tunnel_secret = sensitive(base64sha256(random_password.tunnel_secret.result))
}

# Forgejo の Web / Git over HTTPS だけを通す。SSH は公開しない（Forgejo 側でも無効）。
resource "cloudflare_zero_trust_tunnel_cloudflared_config" "forgejo_trial" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.forgejo_trial.id
  config = {
    ingress = [
      {
        hostname = cloudflare_dns_record.forgejo_trial.name
        service  = "http://forgejo.forgejo-trial.svc.cluster.local:3000"
      },
      {
        service = "http_status:404"
      },
    ]
  }
}

data "cloudflare_zero_trust_tunnel_cloudflared_token" "forgejo_trial" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.forgejo_trial.id
}

resource "aws_ssm_parameter" "forgejo_trial_tunnel_token" {
  name        = "forgejo-trial-tunnel-token"
  description = "BOXP-880 forgejo-trial tunnel token"
  type        = "SecureString"
  value       = sensitive(data.cloudflare_zero_trust_tunnel_cloudflared_token.forgejo_trial.token)
}
