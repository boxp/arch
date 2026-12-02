# BOXP-892: Longhorn の Google Drive バックアップ試験（BOXP-891）専用の Google Cloud プロジェクト。
#
# プロジェクトは本人がコンソールで作成済み（TD-01）。新規作成せず import で取り込んだ（完了済み）。
# 請求先は本人がコンソールで設定した既存の状態をそのまま維持する（BOXP-892 CD-03）。
# Terraform は請求先を設定・変更・解除しない（ignore_changes）。
# OAuth の同意画面・クライアントは公式に API / Terraform で作れないため、ここでは管理しない
# （README.md「コード化しないもの」を参照）。

locals {
  project_id = "boxp-longhorn-drive"
}

# import は apply run 46693861916（2026-12-01）で完了し state に入ったため、import ブロックは外した。

# GCP-0010: auto_create_network は作成時だけ効く属性。既存プロジェクトの import で変える対象ではなく、
#   ネットワーク設定の変更は CD-01（import と API 有効化のみ）の範囲外。VM 等のネットワーク資源は作らない。
# GCP-0079: 監査ログ設定（google_project_iam_audit_config）の追加は IAM 変更で CD-01 の範囲外。
#trivy:ignore:GCP-0010
#trivy:ignore:GCP-0079
resource "google_project" "longhorn_drive" {
  project_id = local.project_id
  name       = "boxp-longhorn-drive"

  # 個人アカウントのため組織・フォルダに属さない。
  # billing_account は書かない。書かないまま管理すると、既存の請求先があるとき plan が
  # 「請求先 → null」を出し、apply で請求先を外してしまう（provider の updateProjectBillingAccount）。
  # そのため ignore_changes で読むだけにし、既存の請求先を変えない。
  # import 後の plan で name に差分や削除・再作成が出たら apply せず、実物に合わせて見直す。

  deletion_policy = "PREVENT"

  lifecycle {
    prevent_destroy = true
    ignore_changes  = [billing_account]
  }
}
