# Creates an Access application to control who can connect.
removed {
  from = cloudflare_access_policy.hermes_agent_policy
  lifecycle {
    destroy = false
  }
}

# Remove stale v5 state entry that has old app-scoped ID from v4->v5 migration.
# GitHub label limit (50 chars) prevents tfmigrate label for this long path,
# so use removed+rename approach instead.
removed {
  from = cloudflare_zero_trust_access_policy.hermes_agent_policy
  lifecycle {
    destroy = false
  }
}

resource "cloudflare_zero_trust_access_application" "hermes_agent" {
  zone_id          = var.zone_id
  name             = "Access application for hermes-agent.b0xp.io"
  domain           = "hermes-agent.b0xp.io"
  session_duration = "24h"
  type             = "self_hosted"
  policies         = [{ id = cloudflare_zero_trust_access_policy.hermes_agent_owner.id }]
}

data "cloudflare_zero_trust_access_identity_providers" "all" {
  account_id = var.account_id
}

locals {
  github_idp_id = [
    for p in data.cloudflare_zero_trust_access_identity_providers.all.result :
    p.id if p.type == "github"
  ][0]
}

# Creates an Access policy for the application.
# Keep the existing policy unchanged for any other consumers.
# Verify the dedicated binding after rollout (BOXP-632).
resource "cloudflare_zero_trust_access_policy" "hermes_agent_access" {
  account_id = var.account_id
  name       = "policy for hermes-agent.b0xp.io"
  decision   = "allow"
  include = [{
    login_method = {
      id = local.github_idp_id
    }
  }]
}

# Read the existing owner identity without copying the address into this root.
data "cloudflare_zero_trust_access_policies" "owner_source" {
  account_id = var.account_id
}

locals {
  codex_auth_owner = one([
    for policy in data.cloudflare_zero_trust_access_policies.owner_source.result :
    policy if policy.name == "policy for codex-auth.b0xp.io (owner via GitHub)"
  ])
  codex_auth_owner_emails = [
    for rule in local.codex_auth_owner.include : rule.email.email if rule.email != null
  ]
}

resource "cloudflare_zero_trust_access_policy" "hermes_agent_owner" {
  account_id = var.account_id
  name       = "policy for hermes-agent.b0xp.io (owner via GitHub)"
  decision   = "allow"
  include = [{
    email = { email = sensitive(one(local.codex_auth_owner_emails)) }
  }]
  require = [{
    login_method = { id = local.github_idp_id }
  }]

  lifecycle {
    precondition {
      condition     = length(local.codex_auth_owner_emails) == 1
      error_message = "hermes-agent requires exactly one owner email."
    }
  }
}
