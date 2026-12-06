# BOXP-1078: temporary Owner-only consent page codex-drive-backup.b0xp.io for the
# production codex-workspace Google Drive backup (restic + rclone, in parallel
# with the Longhorn S3 backup). The Owner re-enters the existing desktop OAuth
# client, consents to drive.file once and confirms the restic key. The page
# (lolice argoproj/codex-drive-backup) stores everything server-side in
# Kubernetes Secrets of its own namespace (no AWS IAM key or SSM, so no secret
# enters the Terraform state) and never shows the token. Remove this file once
# consent, the first backup and the isolated restore check have passed
# (Obsidian Projects/codex-drive-backup/spec.md §2-6).
#
# Same three layers as codex_auth.tf:
# 1. Access: the Owner's email AND a login through the existing GitHub IdP.
# 2. cloudflared: the tunnel ingress requires a valid Access JWT for this
#    application's AUD (tunnel.tf).
# 3. NetworkPolicy in lolice: the page (port 8081) accepts only the k8s
#    cloudflared Pods; the page also refuses requests without the Access
#    JWT header.

locals {
  codex_drive_backup_hostname = "codex-drive-backup.b0xp.io"
}

resource "cloudflare_zero_trust_access_policy" "codex_drive_backup_owner" {
  account_id = var.account_id
  name       = "policy for ${local.codex_drive_backup_hostname} (owner via GitHub)"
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

resource "cloudflare_zero_trust_access_application" "codex_drive_backup" {
  zone_id                     = var.zone_id
  name                        = "Access application for ${local.codex_drive_backup_hostname}"
  domain                      = local.codex_drive_backup_hostname
  type                        = "self_hosted"
  session_duration            = "1h"
  allow_authenticate_via_warp = false
  allowed_idps                = [local.github_idp_id]
  auto_redirect_to_identity   = true
  enable_binding_cookie       = true
  http_only_cookie_attribute  = true
  same_site_cookie_attribute  = "lax"
  app_launcher_visible        = false
  policies                    = [{ id = cloudflare_zero_trust_access_policy.codex_drive_backup_owner.id }]
}

# Published only after the Access application and the JWT-checking ingress
# exist, so the hostname never reaches the tunnel without Access in front.
resource "cloudflare_dns_record" "codex_drive_backup" {
  zone_id = var.zone_id
  name    = local.codex_drive_backup_hostname
  content = "${cloudflare_zero_trust_tunnel_cloudflared.k8s_tunnel.id}.cfargotunnel.com"
  type    = "CNAME"
  ttl     = 1
  proxied = true

  depends_on = [
    cloudflare_zero_trust_access_application.codex_drive_backup,
    cloudflare_zero_trust_tunnel_cloudflared_config.k8s_tunnel,
  ]
}
