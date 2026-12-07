import {
  to = github_actions_repository_permissions.lolice
  id = "lolice"
}

resource "github_actions_repository_permissions" "lolice" {
  repository      = github_repository.lolice.name
  enabled         = true
  allowed_actions = "all"
}

import {
  to = github_workflow_repository_permissions.lolice
  id = "lolice"
}

resource "github_workflow_repository_permissions" "lolice" {
  repository                       = github_repository.lolice.name
  default_workflow_permissions     = "read"
  can_approve_pull_request_reviews = false
}
