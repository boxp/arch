import {
  to = github_actions_repository_permissions.arch
  id = "arch"
}

resource "github_actions_repository_permissions" "arch" {
  repository      = github_repository.arch.name
  enabled         = true
  allowed_actions = "all"
}

import {
  to = github_workflow_repository_permissions.arch
  id = "arch"
}

resource "github_workflow_repository_permissions" "arch" {
  repository                       = github_repository.arch.name
  default_workflow_permissions     = "read"
  can_approve_pull_request_reviews = false
}
