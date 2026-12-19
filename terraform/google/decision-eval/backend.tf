terraform {
  required_version = ">= 1.11"
  backend "s3" {
    bucket = "tfaction-state"
    key    = "terraform/google/decision-eval/v1/terraform.tfstate"
    region = "ap-northeast-1"
  }
  required_providers {
    google = {
      source  = "hashicorp/google"
      version = "~> 8.0"
    }
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
  }
}
