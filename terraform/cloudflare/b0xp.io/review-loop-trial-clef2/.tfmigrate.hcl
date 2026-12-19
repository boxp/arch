migration_dir = "tfmigrate"
history {
  storage "s3" {
    bucket = "tfaction-state"
    key    = "terraform/cloudflare/b0xp.io/review-loop-trial-clef2/tfmigrate-history.json"
    region = "ap-northeast-1"
  }
}
