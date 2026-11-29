# BOXP-815: Owner-only admin page of drive-broker (drive-broker.b0xp.io), used
# once to paste the Drive OAuth client JSON and finish the Google consent.
# The broker itself (lolice argoproj/drive-broker) keeps the Google tokens and
# exposes no delete / trash / permission / publish operation.
#
# Same three layers as codex_auth.tf:
# 1. Access: the Owner's email AND a login through the existing GitHub IdP.
# 2. cloudflared: the tunnel ingress requires a valid Access JWT for this
#    application's AUD (tunnel.tf).
# 3. NetworkPolicy in lolice: the admin port (8081) accepts only the k8s
#    cloudflared Pods; the broker also refuses requests without the Access
#    JWT header.

locals {
  drive_broker_hostname = "drive-broker.b0xp.io"
}

resource "cloudflare_zero_trust_access_policy" "drive_broker_owner" {
  account_id = var.account_id
  name       = "policy for ${local.drive_broker_hostname} (owner via GitHub)"
  decision   = "allow"
  include = [
    for email in local.codex_auth_owner_emails : {
      email = { email = email }
    }
  ]
  require = [{
    login_method = {
      id = local.github_idp_id
    }
  }]
}

resource "cloudflare_zero_trust_access_application" "drive_broker" {
  zone_id                     = var.zone_id
  name                        = "Access application for ${local.drive_broker_hostname}"
  domain                      = local.drive_broker_hostname
  type                        = "self_hosted"
  session_duration            = "1h"
  allow_authenticate_via_warp = false
  allowed_idps                = [local.github_idp_id]
  auto_redirect_to_identity   = true
  enable_binding_cookie       = true
  http_only_cookie_attribute  = true
  same_site_cookie_attribute  = "lax"
  app_launcher_visible        = false
  policies                    = [{ id = cloudflare_zero_trust_access_policy.drive_broker_owner.id }]
}

# Published only after the Access application and the JWT-checking ingress
# exist, so the hostname never reaches the tunnel without Access in front.
resource "cloudflare_dns_record" "drive_broker" {
  zone_id = var.zone_id
  name    = local.drive_broker_hostname
  content = "${cloudflare_zero_trust_tunnel_cloudflared.k8s_tunnel.id}.cfargotunnel.com"
  type    = "CNAME"
  ttl     = 1
  proxied = true

  depends_on = [
    cloudflare_zero_trust_access_application.drive_broker,
    cloudflare_zero_trust_tunnel_cloudflared_config.k8s_tunnel,
  ]
}
