# BOXP-865: TLS は Cloudflare edge の既存 Universal SSL（*.b0xp.io）で終端する。
# Access application と JWT 検証付きの tunnel ingress ができてから DNS を作り、
# Access を通らずに tunnel へ届く時間を作らない。
resource "cloudflare_dns_record" "vrchat_unity" {
  zone_id = var.zone_id
  name    = local.vrchat_unity_hostname
  content = "${cloudflare_zero_trust_tunnel_cloudflared.vrchat_unity.id}.cfargotunnel.com"
  type    = "CNAME"
  ttl     = 1
  proxied = true

  depends_on = [
    cloudflare_zero_trust_access_application.vrchat_unity,
    cloudflare_zero_trust_tunnel_cloudflared_config.vrchat_unity,
  ]
}
