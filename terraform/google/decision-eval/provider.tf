# 認証は GitHub Actions の Workload Identity Federation（tfaction-root.yaml の
# terraform/google/** target group）から渡される短期の資格情報だけを使う。
# 鍵ファイル・トークンはリポジトリにも state にも置かない。
provider "google" {
  project = local.project_id
}

provider "aws" {
  region = "ap-northeast-1"
}
