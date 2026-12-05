# BOXP-1040: Even AI (Even G2 standard app) Custom Agent -> Kohako adapter.
#
# The Even App sends requests from the Owner's phone with
# "Authorization: Bearer <token>" plus its own fixed headers
# (x-openclaw-agent-id: main); the user cannot add custom headers, and it
# allows plain HTTP only for an IP URL. The Owner's phone is enrolled in this Cloudflare One
# organization, so it reaches the adapter the same way as even-g2-main
# (BOXP-318): WARP split tunnel Include /32 (../k8s/split_tunnel.tf) -> this
# tunnel's CIDR route -> the pinned ClusterIP of boxp/lolice
# argoproj/even-g2-lab/service-kohako-evenai.yaml. Nothing is published to the
# Internet and no DNS record or hostname is added
# (Even App URL: http://10.104.181.160:8790/v1/chat/completions).
#
# Keeping the token and the conversation out of Gateway HTTP inspection:
# the Even App only sends plain HTTP to an IP URL, so the adapter listens on
# TCP 8790, not 80. In Gateway's static inspection mode HTTP is inspected only
# on TCP 80 (HTTPS only on 443 with TLS decryption), so this port is handled by
# the L4 (network) policies below alone, which see IPs and ports, not payload.
# The "dynamic" mode (inspect on all ports) would bring this port back into HTTP
# inspection, so the allow policy refuses to plan/apply while it is set.
# Accepted residual risk: WARP and the tunnel are encrypted hops that
# Cloudflare terminates, so this is not end-to-end TLS and the connection token
# and conversation may be handled as plain text inside Cloudflare. The Owner
# chose this plan A for this Owner-only WARP private route (BOXP-1040
# Conditions CD-07, 2026-12-05; the end-to-end TLS of CD-05 was withdrawn), the same trust level as the existing
# kohako-home / kohako-g2 Cloudflare Tunnel hostnames. End-to-end TLS (new
# hostname, public certificate, DNS permission) is out of scope.
#
# Authorization in two layers:
# 1. Gateway network policies below: only the Owner's WARP identity may reach
#    the adapter IP; every other enrolled device (members, service-token
#    devices) is blocked. (Members are already blocked from 10.0.0.0/8 by
#    ../k8s/member_network_isolation.tf; this narrows it to the Owner only.)
# 2. The adapter itself checks the connection token (Bearer) before forwarding
#    anything to Hermes.
locals {
  # Pinned in boxp/lolice argoproj/even-g2-lab/service-kohako-evenai.yaml (spec.clusterIP).
  kohako_evenai_cluster_ip = "10.104.181.160"
  # Service port in boxp/lolice service-kohako-evenai.yaml. Must not be 80 or
  # 443 (Gateway static HTTP/HTTPS inspection ports).
  kohako_evenai_port = 8790

  kohako_evenai_owner_identity = join(" or ", [
    for email in local.kohako_g2_owner_emails : format("identity.email == %s", jsonencode(email))
  ])
}

resource "cloudflare_zero_trust_tunnel_cloudflared_route" "kohako_evenai" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.even_g2_lab.id
  network    = "${local.kohako_evenai_cluster_ip}/32"
  comment    = "BOXP-1040: lolice kohako-evenai ClusterIP (Even AI Custom Agent) for the Owner's WARP"

  # Create the route only after the Owner-only allow/deny policies exist, so
  # no other enrolled device can reach the adapter IP in between.
  depends_on = [cloudflare_zero_trust_gateway_policy.kohako_evenai_block_others]
}

data "cloudflare_zero_trust_gateway_settings" "current" {
  account_id = var.account_id
}

resource "cloudflare_zero_trust_gateway_policy" "kohako_evenai_allow_owner" {
  account_id  = var.account_id
  name        = "kohako-evenai: allow Owner"
  description = "BOXP-1040: only the Owner's WARP identity may reach the Even AI Custom Agent adapter"
  action      = "allow"
  enabled     = true
  filters     = ["l4"]
  precedence  = 1537
  identity    = local.kohako_evenai_owner_identity
  traffic     = format("net.dst.ip == %s and net.dst.port == %d and net.protocol == \"tcp\"", local.kohako_evenai_cluster_ip, local.kohako_evenai_port)

  lifecycle {
    precondition {
      condition     = !contains([80, 443], local.kohako_evenai_port)
      error_message = "kohako-evenai must not use TCP 80/443: Gateway inspects HTTP/HTTPS there and would read the connection token and the conversation."
    }
    precondition {
      condition     = coalesce(try(data.cloudflare_zero_trust_gateway_settings.current.settings.inspection.mode, null), "static") != "dynamic"
      error_message = "Gateway inspection mode is \"dynamic\" (inspect on all ports): it would inspect the plain HTTP to kohako-evenai and read the connection token and the conversation. Keep \"static\" or stop exposing kohako-evenai."
    }
  }
}

resource "cloudflare_zero_trust_gateway_policy" "kohako_evenai_block_others" {
  account_id  = var.account_id
  name        = "kohako-evenai: block everyone else"
  description = "BOXP-1040: deny every other device/identity (and other ports) to the Even AI Custom Agent adapter"
  action      = "block"
  enabled     = true
  filters     = ["l4"]
  precedence  = 1538
  traffic     = format("net.dst.ip == %s", local.kohako_evenai_cluster_ip)

  depends_on = [cloudflare_zero_trust_gateway_policy.kohako_evenai_allow_owner]
}
