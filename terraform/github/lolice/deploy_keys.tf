# argocd-image-updater が lolice へ書き戻すための deploy key (書込み可)。
# key は API が返す公開鍵の写し (秘密鍵ではない)。key が変わると作り直しになる。

import {
  to = github_repository_deploy_key.argocd_image_updater
  id = "lolice:141307619"
}

resource "github_repository_deploy_key" "argocd_image_updater" {
  repository = github_repository.lolice.name
  title      = "argocd-image-updater@lolice"
  key        = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIDGVIr6PZDaTVLy5PMYT5LBvudfh/EPrUndEnBs4g65o"
  read_only  = false

  lifecycle {
    prevent_destroy = true
  }
}
