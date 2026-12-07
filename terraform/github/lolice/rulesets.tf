# main を守る ruleset。bypass は GitHub App 5421698 (常時)。
# 削除・強制 push の禁止、PR 必須、必須チェック 3 つ (gitleaks・status-check・
# argocd-prune-guard)。
#
# 注意: provider は PR 規則の require_extra_approval_for_unattributed_changes
# (実設定は true) を持たない。Terraform が ruleset を更新すると規則全体を送り
# 直してこの値が既定に戻るおそれがあるため、ruleset は Terraform から更新しない
# (取り込みのみ)。変更が要るときは先に provider の対応を確かめること。
# bypass_actors の公開は本人承認済み (BOXP-1114 CD-09)。

import {
  to = github_repository_ruleset.block_main
  id = "lolice:509073"
}

resource "github_repository_ruleset" "block_main" {
  name        = "block main"
  repository  = github_repository.lolice.name
  target      = "branch"
  enforcement = "active"

  conditions {
    ref_name {
      include = ["~DEFAULT_BRANCH"]
      exclude = []
    }
  }

  bypass_actors {
    actor_id    = 5421698
    actor_type  = "Integration"
    bypass_mode = "always"
  }

  rules {
    deletion         = true
    non_fast_forward = true

    pull_request {
      required_approving_review_count   = 0
      dismiss_stale_reviews_on_push     = false
      require_code_owner_review         = false
      require_last_push_approval        = false
      required_review_thread_resolution = false
      allowed_merge_methods             = ["merge", "squash", "rebase"]
    }

    required_status_checks {
      strict_required_status_checks_policy = false
      do_not_enforce_on_create             = false

      required_check {
        context        = "gitleaks"
        integration_id = 15368 # GitHub Actions
      }

      required_check {
        context        = "status-check"
        integration_id = 15368 # GitHub Actions
      }

      required_check {
        context        = "argocd-prune-guard"
        integration_id = 15368 # GitHub Actions
      }
    }
  }
}
