migration_dir = "tfmigrate"
history {
  storage "s3" {
    bucket = "tfaction-state"
    key    = "terraform/cloudflare/b0xp.io/workers-ai-usage/tfmigrate-history.json"
    region = "ap-northeast-1"
  }
}
