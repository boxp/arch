# BOXP-891 TD-01: Longhorn の Google Drive バックアップ試験の OAuth クライアント（デスクトップ アプリ・drive.file）を置く、
# 本人がバックアップ先 Drive のアカウントで作った Personal mode のプロジェクト。
#
# - プロジェクトは本人がコンソールで作成済み。新規作成せず import で取り込む（Terraform からは作らない・消さない）。
# - import 後の plan で number が本人申告の候補 706050550888 と一致するかを照合する。
#   一致しない・name に差分・削除や再作成が出る場合は apply せず、実物に合わせて見直す。
# - 請求先は管理しない（ignore_changes。書かずに管理すると請求先を外す差分が出るため）。追加課金なし。
# - OAuth の同意画面・クライアントは公式に API / Terraform で作れないため管理しない（README.md）。
# - 既存の boxp-longhorn-drive（../longhorn-drive）とは別。そちらは変更しない。

locals {
  # 表示名 personal-mode-app の実 ID（番号 706050550888 から本人の Cloud Shell 照会で確認、BOXP-902）
  project_id = "starry-minutia-516500-h5"
}

import {
  to = google_project.personal_mode_app
  id = local.project_id
}

# GCP-0010: auto_create_network は作成時だけ効く属性で、既存プロジェクトの import で変える対象ではない。
# GCP-0079: 監査ログ設定（IAM 変更）は TD-01 の範囲外。
#trivy:ignore:GCP-0010
#trivy:ignore:GCP-0079
resource "google_project" "personal_mode_app" {
  project_id = local.project_id
  # 表示名はコンソールの作成時の値。plan で差分が出たら実物に合わせる（変更はしない）。
  name = "personal-mode-app"

  deletion_policy = "PREVENT"

  lifecycle {
    prevent_destroy = true
    ignore_changes  = [billing_account]
  }
}
