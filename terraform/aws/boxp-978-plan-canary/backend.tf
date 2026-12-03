terraform {
  required_version = ">= 1.4"
  backend "s3" {
    bucket = "tfaction-state"
    key    = "terraform/aws/boxp-978-plan-canary/v1/terraform.tfstate"
    region = "ap-northeast-1"
  }
}
