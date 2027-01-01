resource "random_password" "tunnel_secret" {
  length = 64

  # BOXP-1014 (INC-10): 露出の可能性がある tunnel token の交換。値を変えると
  # tunnel_secret がその場で更新され（tunnel ID・DNS は不変）、SSM の token も
  # 新しくなる。
  keepers = {
    rotation = "BOXP-1014"
  }
}

resource "cloudflare_zero_trust_tunnel_cloudflared" "even_g2_lab" {
  account_id    = var.account_id
  name          = "cloudflare even-g2-lab tunnel"
  config_src    = "cloudflare"
  tunnel_secret = sensitive(base64sha256(random_password.tunnel_secret.result))
}

resource "cloudflare_zero_trust_tunnel_cloudflared_config" "even_g2_lab" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.even_g2_lab.id

  config = {
    ingress = [
      {
        hostname = local.even_g2_main_hostname
        service  = "http://even-g2-main.even-g2-lab.svc.cluster.local:80"
      },
      {
        # BOXP-328: Kohako G2 over HTTPS (dns.tf / access.tf). Only /kohako/
        # is routed, to a dedicated Service (nginx :8081) that the private L4
        # route (even-g2-main ClusterIP) cannot reach. cloudflared also
        # validates the Access JWT (signature, issuer and this application's
        # AUD) and rejects requests without it.
        hostname = local.kohako_g2_hostname
        path     = "^/kohako/"
        service  = "http://kohako-g2-web.even-g2-lab.svc.cluster.local:80"
        origin_request = {
          access = {
            required  = true
            team_name = local.zero_trust_team_name
            aud_tag   = [cloudflare_zero_trust_access_application.kohako_g2.aud]
          }
        }
      },
      {
        # BOXP-736: 試験入口。現行 kohako-g2 と同じ Service・同じ path 制限で、
        # JWT はこの hostname の試験 Access application の AUD だけを受け付ける。
        hostname = local.kohako_g2_trial_hostname
        path     = "^/kohako/"
        service  = "http://kohako-g2-web.even-g2-lab.svc.cluster.local:80"
        origin_request = {
          access = {
            required  = true
            team_name = local.zero_trust_team_name
            aud_tag   = [cloudflare_zero_trust_access_application.kohako_g2_trial.aud]
          }
        }
      },
      {
        # BOXP-1304: スマホ中継アプリの端末の口（kohako_phone_relay.tf）。下の Studio・家の
        # ingress より前に置き、このパスだけは端末用 Access application の AUD の JWT だけを
        # 受け付ける（本人の JWT や家の AUD では通らない）。
        hostname = local.kohako_studio_hostname
        path     = "^/kohako/api/v1/phone-relay/device/"
        service  = "http://kohako-studio.kohako-studio.svc.cluster.local:80"
        origin_request = {
          access = {
            required  = true
            team_name = local.zero_trust_team_name
            aud_tag   = [cloudflare_zero_trust_access_application.kohako_phone_relay_device.aud]
          }
        }
      },
      {
        # BOXP-1304: 同上（家の hostname）。
        hostname = local.kohako_home_hostname
        path     = "^/kohako/api/v1/phone-relay/device/"
        service  = "http://kohako-studio.kohako-studio.svc.cluster.local:80"
        origin_request = {
          access = {
            required  = true
            team_name = local.zero_trust_team_name
            aud_tag   = [cloudflare_zero_trust_access_application.kohako_phone_relay_device.aud]
          }
        }
      },
      {
        # BOXP-1557: kohako CLI の「登録した端末」の入口（kohako_cli_device.tf）。家の ingress より前に置き、
        # このパスだけは端末用 Access application の AUD の JWT だけを受け付ける。
        hostname = local.kohako_home_hostname
        path     = "^/kohako/cli-device/"
        service  = "http://kohako-studio.kohako-studio.svc.cluster.local:80"
        origin_request = {
          access = {
            required  = true
            team_name = local.zero_trust_team_name
            aud_tag   = [cloudflare_zero_trust_access_application.kohako_cli_device.aud]
          }
        }
      },
      {
        # BOXP-441: Studio also requires its own Access JWT at the tunnel.
        hostname = local.kohako_studio_hostname
        path     = "^/(kohako/|healthz$)"
        service  = "http://kohako-studio.kohako-studio.svc.cluster.local:80"
        origin_request = {
          access = {
            required  = true
            team_name = local.zero_trust_team_name
            aud_tag   = [cloudflare_zero_trust_access_application.kohako_studio.aud]
          }
        }
      },
      {
        # BOXP-500 TD-01: kohako-home.b0xp.io は Studio と同じ Service・同じ AUD。
        # ルート / は nginx が /kohako/home.html へ相対リダイレクトする。
        hostname = local.kohako_home_hostname
        path     = "^/($|kohako/|healthz$)"
        service  = "http://kohako-studio.kohako-studio.svc.cluster.local:80"
        origin_request = {
          access = {
            required  = true
            team_name = local.zero_trust_team_name
            aud_tag   = [cloudflare_zero_trust_access_application.kohako_studio.aud]
          }
        }
      },
      {
        service = "http_status:404"
      }
    ]
  }
}

data "cloudflare_zero_trust_tunnel_cloudflared_token" "even_g2_lab" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.even_g2_lab.id
}

resource "aws_ssm_parameter" "even_g2_lab_tunnel_token" {
  name        = "even-g2-lab-tunnel-token"
  description = "for even-g2-lab tunnel token"
  type        = "SecureString"
  value       = sensitive(data.cloudflare_zero_trust_tunnel_cloudflared_token.even_g2_lab.token)
}

# BOXP-318: the former private hostname route never became reachable from WARP
# clients (Gateway logs show the query answered without an initial resolved IP,
# and cloudflared would resolve the hostname itself at L4 instead of using the
# ingress rule). Route the Service ClusterIP through this tunnel instead, matching
# the proven WARP -> tunnel -> private IP path used by codex-workspace.
# The ClusterIP is pinned in boxp/lolice argoproj/even-g2-lab/service.yaml.
resource "cloudflare_zero_trust_tunnel_cloudflared_route" "even_g2_main" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.even_g2_lab.id
  network    = "${local.even_g2_main_cluster_ip}/32"
  comment    = "lolice even-g2-main ClusterIP for WARP access"
}
