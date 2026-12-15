# Creates an Access application to control who can connect.
resource "cloudflare_zero_trust_access_application" "k8s" {
  zone_id          = var.zone_id
  name             = "Access application for k8s.b0xp.io"
  domain           = "k8s.b0xp.io"
  session_duration = "24h"
  type             = "self_hosted"

  policies = [{ id = cloudflare_zero_trust_access_policy.github_actions_access.id }]

  lifecycle {
    ignore_changes = [http_only_cookie_attribute, policies, self_hosted_domains, destinations, app_launcher_visible]
  }
}

resource "cloudflare_zero_trust_access_policy" "github_actions_access" {
  account_id = var.account_id
  name       = "GitHub Actions Access Policy"
  decision   = "allow"

  include = [{
    service_token = {
      token_id = var.service_token_id
    }
  }]

  lifecycle {
    ignore_changes = [session_duration]
  }
}

resource "cloudflare_zero_trust_access_application" "codex_task_board" {
  zone_id          = var.zone_id
  name             = "Access application for codex-task-board.b0xp.io"
  domain           = "codex-task-board.b0xp.io"
  session_duration = "24h"
  type             = "self_hosted"
  policies         = [{ id = cloudflare_zero_trust_access_policy.codex_task_board_owner.id }]

  lifecycle {
    ignore_changes = [http_only_cookie_attribute]
  }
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

# Keep the existing policy unchanged for any other consumers.
# Verify the dedicated binding after rollout (BOXP-632).
resource "cloudflare_zero_trust_access_policy" "codex_task_board_policy" {
  account_id = var.account_id
  name       = "policy for codex-task-board.b0xp.io"
  decision   = "allow"
  include = [{
    login_method = {
      id = local.github_idp_id
    }
  }]

  lifecycle {
    ignore_changes = [session_duration]
  }
}

resource "cloudflare_zero_trust_access_policy" "codex_task_board_owner" {
  account_id = var.account_id
  name       = "policy for codex-task-board.b0xp.io (owner via GitHub)"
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
      error_message = "codex-task-board requires exactly one owner email."
    }
  }
}
