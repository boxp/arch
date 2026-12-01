locals {
  domain = "forgejo-trial.b0xp.io"
}

# forgejo-trial.b0xp.io を Tunnel へ向ける。Access を効かせるため proxied にする。
resource "cloudflare_dns_record" "forgejo_trial" {
  zone_id = var.zone_id
  name    = local.domain
  content = "${cloudflare_zero_trust_tunnel_cloudflared.forgejo_trial.id}.cfargotunnel.com"
  type    = "CNAME"
  ttl     = 1
  proxied = true
}
