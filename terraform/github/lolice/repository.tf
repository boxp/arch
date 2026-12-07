# boxp/lolice の既存設定を、値を変えずに Terraform 管理へ取り込む (BOXP-1114)。
# ここに書いた値は取り込み時点の実設定の写しで、設定変更を意図したものではない。
# 画面で設定を変えたら、この定義も同じ値に直すこと。
# この target に secret・variable の値・webhook を入れないこと (state と plan は
# CI から読める場所に置かれる)。

import {
  to = github_repository.lolice
  id = "lolice"
}

# 公開リポジトリは意図した設定 (取り込みで値を変えない)。
#trivy:ignore:GIT-0001
resource "github_repository" "lolice" {
  name        = "lolice"
  description = "My on premise kubernetes cluster"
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
  # 実設定 (GET /vulnerability-alerts = 204) と同じ値。provider では非推奨だが、
  # 別資源 github_repository_vulnerability_alerts だと trivy GIT-0003 が
  # 有効と判定できないため、取り込み段階ではこの属性で持つ。
  vulnerability_alerts = true

  lifecycle {
    prevent_destroy = true
  }
}

import {
  to = github_repository_dependabot_security_updates.lolice
  id = "lolice"
}

resource "github_repository_dependabot_security_updates" "lolice" {
  repository = github_repository.lolice.name
  enabled    = true
}
