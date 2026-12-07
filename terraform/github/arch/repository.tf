# boxp/arch の既存設定を、値を変えずに Terraform 管理へ取り込む (BOXP-1114)。
# ここに書いた値は取り込み時点の実設定の写しで、設定変更を意図したものではない。
# 画面で設定を変えたら、この定義も同じ値に直すこと。
# この target に secret・variable の値・webhook を入れないこと (state と plan は
# CI から読める場所に置かれる)。

import {
  to = github_repository.arch
  id = "arch"
}

resource "github_repository" "arch" {
  name        = "arch"
  description = "My infra structure"
  visibility  = "public"

  has_issues      = true
  has_projects    = true
  has_wiki        = true
  has_discussions = false

  allow_merge_commit     = true
  allow_squash_merge     = true
  allow_rebase_merge     = true
  allow_auto_merge       = true
  allow_update_branch    = false
  delete_branch_on_merge = true

  squash_merge_commit_title   = "COMMIT_OR_PR_TITLE"
  squash_merge_commit_message = "COMMIT_MESSAGES"
  merge_commit_title          = "MERGE_MESSAGE"
  merge_commit_message        = "PR_TITLE"

  # security_and_analysis は書かない (secret scanning などは無効のまま触らない)。
  # vulnerability_alerts は provider で非推奨のため書かない。

  lifecycle {
    prevent_destroy = true
  }
}

import {
  to = github_repository_dependabot_security_updates.arch
  id = "arch"
}

resource "github_repository_dependabot_security_updates" "arch" {
  repository = github_repository.arch.name
  enabled    = true
}
