# BOXP-1305 (CD-05): Decision 候補（Gemini）の測定は 2026-12-19 に済み、鍵と SSM は削除済み
# （arch#17049、apply run 50434979673 で 2 destroyed）。
#
# 残っていたプロジェクトと API 有効化を、実物には触れずに state から外す（destroy = false）。
# - プロジェクト boxp-decision-eval-1305 自体は消さない。消すかどうかは本人の判断。
# - API の有効化もそのまま残る（請求先なしで、鍵が無いので使えない）。
# 次の PR でこのディレクトリごと消す。

locals {
  project_id = "boxp-decision-eval-1305"
}

removed {
  from = google_project_service.enabled

  lifecycle {
    destroy = false
  }
}

removed {
  from = google_project.decision_eval

  lifecycle {
    destroy = false
  }
}
