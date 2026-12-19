variable "account_id" {
  description = "The account ID of the Cloudflare account."
  type        = string
  default     = "1984a4314b3e75f3bedce97c7a8e0c81"
}

variable "expires_on" {
  description = "Expiry (UTC) of the trial token: one day after the trial ends (2027-02-13T08:00:19Z). Cloudflare rejects the token after this time even if this code is not removed."
  type        = string
  default     = "2027-02-14T08:00:00Z"
}
