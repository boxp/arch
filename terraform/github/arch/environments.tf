# deploy 用 environment。3 つとも main からの実行だけを許す (branch policy は
# 画面で設定済みのものをそのまま使い、ここでは管理しない)。
# environment の secret・variable は値を取り込めないため管理しない。
# github-terraform-apply (BOXP-1114 で追加、apply 用 token の置き場) は対象外。

locals {
  environments = toset([
    "lolice-architecture-deploy",
    "lolice-lineage-deploy",
    "portfolio-stage-private",
  ])
}

import {
  for_each = local.environments
  to       = github_repository_environment.this[each.key]
  id       = "arch:${each.key}"
}

resource "github_repository_environment" "this" {
  for_each = local.environments

  repository        = github_repository.arch.name
  environment       = each.key
  can_admins_bypass = true

  deployment_branch_policy {
    protected_branches     = false
    custom_branch_policies = true
  }

  lifecycle {
    prevent_destroy = true
  }
}
