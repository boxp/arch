resource "cloudflare_zero_trust_device_default_profile" "warp_include" {
  account_id = var.account_id

  lifecycle {
    ignore_changes = [exclude, dns_search_suffixes]
  }

  include = [
    {
      address     = "192.168.10.29/32"
      description = "ark asa"
    },
    {
      address     = "192.168.10.30/32"
      description = "minecraft"
    },
    {
      address     = "192.168.10.31/32"
      description = "starRupture"
    },
    {
      address     = "192.168.10.88/32"
      description = "Grafana"
    },
    {
      address     = "192.168.10.95/32"
      description = "llama-server"
    },
    {
      address     = "192.168.10.96/32"
      description = "Kubernetes Dashboard"
    },
    {
      address     = "192.168.10.97/32"
      description = "palserver"
    },
    {
      address     = "192.168.10.98/32"
      description = "argocd"
    },
    {
      address     = "192.168.10.99/32"
      description = "lolice"
    },
    {
      address     = "192.168.10.100/32"
      description = "Ooedo"
    },
    {
      address     = "192.168.10.101/32"
      description = "golyat-1"
    },
    {
      address     = "192.168.10.102/32"
      description = "shanghai-1"
    },
    {
      address     = "192.168.10.103/32"
      description = "shanghai-2"
    },
    {
      address     = "192.168.10.104/32"
      description = "shanghai-3"
    },
    {
      address     = "192.168.10.105/32"
      description = "golyat-2"
    },
    {
      address     = "192.168.10.107/32"
      description = "golyat-4"
    },
    {
      address     = "192.168.10.108/32"
      description = "palserver-2"
    },
    {
      address     = "10.104.181.159/32"
      description = "even-g2-main"
    },
    {
      # BOXP-1040: Even AI Custom Agent adapter (lolice kohako-evenai ClusterIP).
      # Routed by the even-g2-lab tunnel; only the Owner identity passes Gateway
      # (../even-g2-lab/kohako_evenai.tf).
      address     = "10.104.181.160/32"
      description = "kohako-evenai (Even AI Custom Agent)"
    },
    {
      # BOXP-1403: VRChat contact OSC (UDP 9001, lolice kohako-vrchat-osc ClusterIP).
      # Routed by its own tunnel; only the Owner identity passes Gateway
      # (../even-g2-lab/kohako_vrchat_osc.tf).
      address     = "10.104.181.161/32"
      description = "kohako-vrchat-osc (VRChat contact OSC)"
    },
    {
      # BOXP-328: send Kohako G2 (published route on Cloudflare shared IPs)
      # through WARP/Gateway so the Access "Require Gateway" posture matches.
      # Side effect: other sites on the same Cloudflare IPs also go through
      # WARP while connected (rules are built from the IPs resolved at connect).
      host        = "kohako-g2.b0xp.io"
      description = "kohako-g2 (Access Require Gateway)"
    },
    {
      # BOXP-441: Kohako Studio reuses the kohako-g2 Owner policy (Require
      # Gateway). Without this host the Owner device sent kohako-studio traffic
      # outside WARP ("WARP off / Gateway off") and Access returned 403.
      # Same shared-IP side effect as kohako-g2.b0xp.io above.
      host        = "kohako-studio.b0xp.io"
      description = "kohako-studio (Access Require Gateway)"
    },
    {
      # BOXP-328: Split Tunnels Include mode must also include the team domain
      # (<team>.cloudflareaccess.com) for device posture checks and client
      # sessions (Cloudflare docs: "Routes for Split Tunnels Include mode").
      # The Owner device hit "Please enable WARP" on the team domain while only
      # kohako-g2.b0xp.io was included. Same shared-IP side effect as above.
      host        = data.cloudflare_zero_trust_organization.current.auth_domain
      description = "Access team domain (One Client auth / Require Gateway)"
    },
  ]
}

import {
  to = cloudflare_zero_trust_device_default_profile.warp_include
  id = var.account_id
}
