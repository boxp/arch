resource "random_password" "tunnel_secret" {
  length = 64
}

resource "cloudflare_zero_trust_tunnel_cloudflared" "k8s_tunnel" {
  account_id    = var.account_id
  name          = "cloudflare k8s tunnel"
  tunnel_secret = sensitive(base64sha256(random_password.tunnel_secret.result))
}

# Creates the configuration for the tunnel.
resource "cloudflare_zero_trust_tunnel_cloudflared_config" "k8s_tunnel" {
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.k8s_tunnel.id
  account_id = var.account_id
  config = {
    ingress = [
      {
        hostname = cloudflare_dns_record.k8s.name
        service  = "http://argocd-server.argocd.svc.cluster.local:8080"
      },
      {
        hostname = cloudflare_dns_record.codex_task_board.name
        service  = "http://codex-task-board-dashboard.codex-workspace.svc.cluster.local:8080"
      },
      {
        # BOXP-634 (codex_auth.tf): cloudflared rejects requests without a valid
        # Access JWT for this application before they reach the gateway.
        hostname = local.codex_auth_hostname
        service  = "http://codex-auth-gateway.codex-workspace.svc.cluster.local:8095"
        origin_request = {
          access = {
            required  = true
            team_name = local.zero_trust_team_name
            aud_tag   = [cloudflare_zero_trust_access_application.codex_auth.aud]
          }
        }
      },
      {
        # BOXP-714 (pi_web_trial.tf): Pi Web trial gate (Access port 4319 in the
        # codex-workspace Pod). cloudflared requires this application's Access JWT.
        hostname = local.pi_web_trial_hostname
        service  = "http://pi-web-trial.codex-workspace.svc.cluster.local:4319"
        origin_request = {
          access = {
            required  = true
            team_name = local.zero_trust_team_name
            aud_tag   = [cloudflare_zero_trust_access_application.pi_web_trial.aud]
          }
        }
      },
      {
        # BOXP-815 (drive_broker.tf): drive-broker admin page (port 8081). cloudflared
        # requires this application's Access JWT.
        hostname = local.drive_broker_hostname
        service  = "http://drive-broker-admin.drive-broker.svc.cluster.local:8081"
        origin_request = {
          access = {
            required  = true
            team_name = local.zero_trust_team_name
            aud_tag   = [cloudflare_zero_trust_access_application.drive_broker.aud]
          }
        }
      },
      {
        # BOXP-891 (longhorn_gdrive_test.tf, test only): dedicated-client drive.file
        # consent page for the Longhorn -> rclone -> Google Drive capacity test.
        # cloudflared requires this application's Access JWT.
        hostname = local.longhorn_gdrive_test_hostname
        service  = "http://consent.longhorn-gdrive-test.svc.cluster.local:8081"
        origin_request = {
          access = {
            required  = true
            team_name = local.zero_trust_team_name
            aud_tag   = [cloudflare_zero_trust_access_application.longhorn_gdrive_test.aud]
          }
        }
      },
      {
        # BOXP-1078 (codex_drive_backup.tf, temporary): production Drive backup
        # consent page (drive.file + restic key confirmation).
        # cloudflared requires this application's Access JWT.
        hostname = local.codex_drive_backup_hostname
        service  = "http://consent.codex-drive-backup.svc.cluster.local:8081"
        origin_request = {
          access = {
            required  = true
            team_name = local.zero_trust_team_name
            aud_tag   = [cloudflare_zero_trust_access_application.codex_drive_backup.aud]
          }
        }
      },
      {
        service = "http_status:404"
      },
    ]
    origin_request = {}
  }

  lifecycle {
    ignore_changes = [created_at, source, version]
  }
}

resource "cloudflare_zero_trust_tunnel_cloudflared_route" "codex_workspace" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.k8s_tunnel.id
  network    = "192.168.10.98/32"
  comment    = "lolice codex-workspace LoadBalancer for WARP access"
}

# Look up the existing route UUID so the import block below can import it into state.
# The v4 state entry (cloudflare_zero_trust_tunnel_route.codex_workspace) was removed
# via tfmigrate during the v4→v5 provider migration, leaving this route untracked.
# Using both network_subset and network_superset ensures exactly the /32 is matched.
data "cloudflare_zero_trust_tunnel_cloudflared_route" "codex_workspace" {
  account_id = var.account_id
  filter = {
    network_subset   = "192.168.10.98/32"
    network_superset = "192.168.10.98/32"
    is_deleted       = false
  }
}

import {
  to = cloudflare_zero_trust_tunnel_cloudflared_route.codex_workspace
  id = "${var.account_id}/${data.cloudflare_zero_trust_tunnel_cloudflared_route.codex_workspace.id}"
}
