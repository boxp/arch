# BOXP-891 (test only, restored from BOXP-869 #15947): Owner-only consent page
# longhorn-gdrive-test.b0xp.io, used once to enter the dedicated OAuth client and
# consent to Google Drive drive.file for the Longhorn -> rclone capacity test.
# The page (lolice argoproj/longhorn-gdrive-test) stores the client and the rclone
# token server-side in Kubernetes Secrets of its own namespace (no AWS IAM key or
# SSM, so no secret enters the Terraform state) and never shows them. Remove this
# file after the test.
#
# Same three layers as codex_auth.tf:
# 1. Access: the Owner's email AND a login through the existing GitHub IdP.
# 2. cloudflared: the tunnel ingress requires a valid Access JWT for this
#    application's AUD (tunnel.tf).
# 3. NetworkPolicy in lolice: the page (port 8081) accepts only the k8s
#    cloudflared Pods; the page also refuses requests without the Access
#    JWT header.

locals {
  longhorn_gdrive_test_hostname = "longhorn-gdrive-test.b0xp.io"
}

resource "cloudflare_zero_trust_access_policy" "longhorn_gdrive_test_owner" {
  account_id = var.account_id
  name       = "policy for ${local.longhorn_gdrive_test_hostname} (owner via GitHub)"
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

resource "cloudflare_zero_trust_access_application" "longhorn_gdrive_test" {
  zone_id                     = var.zone_id
  name                        = "Access application for ${local.longhorn_gdrive_test_hostname}"
  domain                      = local.longhorn_gdrive_test_hostname
  type                        = "self_hosted"
  session_duration            = "1h"
  allow_authenticate_via_warp = false
  allowed_idps                = [local.github_idp_id]
  auto_redirect_to_identity   = true
  enable_binding_cookie       = true
  http_only_cookie_attribute  = true
  same_site_cookie_attribute  = "lax"
  app_launcher_visible        = false
  policies                    = [{ id = cloudflare_zero_trust_access_policy.longhorn_gdrive_test_owner.id }]
}

# Published only after the Access application and the JWT-checking ingress
# exist, so the hostname never reaches the tunnel without Access in front.
resource "cloudflare_dns_record" "longhorn_gdrive_test" {
  zone_id = var.zone_id
  name    = local.longhorn_gdrive_test_hostname
  content = "${cloudflare_zero_trust_tunnel_cloudflared.k8s_tunnel.id}.cfargotunnel.com"
  type    = "CNAME"
  ttl     = 1
  proxied = true

  depends_on = [
    cloudflare_zero_trust_access_application.longhorn_gdrive_test,
    cloudflare_zero_trust_tunnel_cloudflared_config.k8s_tunnel,
  ]
}
