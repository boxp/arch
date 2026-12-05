# BOXP-1040: Even AI (Even G2 standard app) Custom Agent -> Kohako adapter.
#
# The Even App sends requests from the Owner's phone with
# "Authorization: Bearer <token>" plus its own fixed headers
# (x-openclaw-agent-id: main); the user cannot add custom headers. The Owner's
# phone is enrolled in this Cloudflare One organization, so it reaches the
# adapter the same way as even-g2-main (BOXP-318): Gateway DNS answers
# kohako-evenai.b0xp.io with the pinned ClusterIP (no public DNS record),
# WARP split tunnel Include /32 (../k8s/split_tunnel.tf) -> this tunnel's CIDR
# route -> boxp/lolice argoproj/even-g2-lab/service-kohako-evenai.yaml.
# Nothing is published to the Internet.
# Even App URL: https://kohako-evenai.b0xp.io:8790/v1/chat/completions
#
# End-to-end TLS (BOXP-1040 Conditions CD-05, Owner-approved 2026-12-05): the
# adapter itself terminates HTTPS with a Let's Encrypt certificate for
# kohako-evenai.b0xp.io (issued in the Pod by lego via DNS-01 with an
# Owner-created DNS-edit token for b0xp.io). WARP and the tunnel only carry the
# TLS ciphertext, so Cloudflare cannot read the connection token or the
# conversation. The earlier plain-HTTP route (CD-04) is not used.
# Defence in depth: the port stays off 80/443 and the allow policy refuses to
# plan/apply while Gateway inspects all ports ("dynamic"), so Gateway never
# tries to intercept this TLS (an interception attempt would fail the phone's
# certificate check, not expose plain text).
#
# Authorization in two layers:
# 1. Gateway network policies below: only the Owner's WARP identity may reach
#    the adapter IP; every other enrolled device (members, service-token
#    devices) is blocked. (Members are already blocked from 10.0.0.0/8 by
#    ../k8s/member_network_isolation.tf; this narrows it to the Owner only.)
# 2. The adapter itself checks the connection token (Bearer, inside TLS)
#    before forwarding anything to Hermes.
locals {
  # Pinned in boxp/lolice argoproj/even-g2-lab/service-kohako-evenai.yaml (spec.clusterIP).
  kohako_evenai_cluster_ip = "10.104.181.160"
  # Name on the adapter's public certificate; resolvable only through Gateway DNS.
  kohako_evenai_hostname = "kohako-evenai.b0xp.io"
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
      error_message = "kohako-evenai must not use TCP 80/443: Gateway inspects HTTP/HTTPS there and would try to intercept the end-to-end TLS."
    }
    precondition {
      condition     = coalesce(try(data.cloudflare_zero_trust_gateway_settings.current.settings.inspection.mode, null), "static") != "dynamic"
      error_message = "Gateway inspection mode is \"dynamic\" (inspect on all ports): it would try to intercept the end-to-end TLS to kohako-evenai. Keep \"static\" or stop exposing kohako-evenai."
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

# Private name for the adapter (same approach as even_g2_main_override in
# dns_policy.tf): WARP clients send DNS to Gateway, which answers only this
# hostname with the pinned ClusterIP. No public DNS record is created; lego only
# adds a temporary _acme-challenge TXT record through the Cloudflare API.
resource "cloudflare_zero_trust_gateway_policy" "kohako_evenai_override" {
  account_id  = var.account_id
  name        = "kohako-evenai private override"
  description = "BOXP-1040: answer kohako-evenai.b0xp.io with the lolice kohako-evenai ClusterIP for WARP clients"
  action      = "override"
  enabled     = true
  filters     = ["dns"]
  traffic     = "dns.fqdn == \"${local.kohako_evenai_hostname}\""
  rule_settings = {
    override_ips = [local.kohako_evenai_cluster_ip]
  }
}
