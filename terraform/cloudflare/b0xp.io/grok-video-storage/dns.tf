# BOXP-1368: TLS は Cloudflare edge の既存 Universal SSL（*.b0xp.io）で終端する。
resource "cloudflare_dns_record" "grok_video" {
  zone_id = var.zone_id
  name    = local.grok_video_hostname
  content = "${cloudflare_zero_trust_tunnel_cloudflared.grok_video.id}.cfargotunnel.com"
  type    = "CNAME"
  ttl     = 1
  proxied = true

  depends_on = [cloudflare_zero_trust_tunnel_cloudflared_config.grok_video]
}
