# BOXP-1040: Even AI (Even G2 standard app) Custom Agent -> Kohako adapter.
#
# The Even App sends requests from the Owner's phone with only
# "Authorization: Bearer <token>" (no custom headers) and allows plain HTTP only
# for an IP URL. The Owner's phone is enrolled in this Cloudflare One
# organization, so it reaches the adapter the same way as even-g2-main
# (BOXP-318): WARP split tunnel Include /32 (../k8s/split_tunnel.tf) -> this
# tunnel's CIDR route -> the pinned ClusterIP of boxp/lolice
# argoproj/even-g2-lab/service-kohako-evenai.yaml. Nothing is published to the
# Internet and no DNS record or hostname is added (URL: http://10.104.181.160/).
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

  kohako_evenai_owner_identity = join(" or ", [
    for email in local.kohako_g2_owner_emails : format("identity.email == %s", jsonencode(email))
  ])
}

resource "cloudflare_zero_trust_tunnel_cloudflared_route" "kohako_evenai" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.even_g2_lab.id
  network    = "${local.kohako_evenai_cluster_ip}/32"
  comment    = "BOXP-1040: lolice kohako-evenai ClusterIP (Even AI Custom Agent) for the Owner's WARP"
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
  traffic     = format("net.dst.ip == %s and net.dst.port == 80 and net.protocol == \"tcp\"", local.kohako_evenai_cluster_ip)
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
