variable "account_id" {
  description = "The account ID of the Cloudflare account."
  type        = string
  default     = "1984a4314b3e75f3bedce97c7a8e0c81"
}

variable "expires_on" {
  description = "Expiry (UTC) of the measurement token. Cloudflare rejects the token after this time even if this code is not removed."
  type        = string
  default     = "2026-12-26T00:00:00Z"
}
