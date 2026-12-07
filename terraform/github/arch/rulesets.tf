# main を守る ruleset 2 本。規則の中身は同じで、違いは bypass の有無だけ
# (block main branch: bypass なし / status-check: 管理者ロールが PR 経由で bypass 可)。
# 重複の整理は設定変更になるためここでは行わない。
#
# 注意: provider は PR 規則の require_extra_approval_for_unattributed_changes
# (実設定は true) を持たない。Terraform が ruleset を更新すると規則全体を送り
# 直してこの値が既定に戻るおそれがあるため、ruleset は Terraform から更新しない
# (取り込みのみ)。変更が要るときは先に provider の対応を確かめること。

import {
  to = github_repository_ruleset.block_main_branch
  id = "arch:508838"
}

resource "github_repository_ruleset" "block_main_branch" {
  name        = "block main branch"
  repository  = github_repository.arch.name
  target      = "branch"
  enforcement = "active"

  conditions {
    ref_name {
      include = ["~DEFAULT_BRANCH"]
      exclude = []
    }
  }

  rules {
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
        context        = "status-check"
        integration_id = 15368 # GitHub Actions
      }
    }
  }
}

import {
  to = github_repository_ruleset.status_check
  id = "arch:4136226"
}

resource "github_repository_ruleset" "status_check" {
  name        = "status-check"
  repository  = github_repository.arch.name
  target      = "branch"
  enforcement = "active"

  conditions {
    ref_name {
      include = ["~DEFAULT_BRANCH"]
      exclude = []
    }
  }

  bypass_actors {
    actor_id    = 5 # Repository admin role
    actor_type  = "RepositoryRole"
    bypass_mode = "pull_request"
  }

  rules {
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
        context        = "status-check"
        integration_id = 15368 # GitHub Actions
      }
    }
  }
}
