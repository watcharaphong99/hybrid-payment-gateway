variable "aws_region" {
  description = "AWS region (LocalStack default)."
  type        = string
  default     = "ap-southeast-1"
}

variable "localstack_endpoint" {
  description = "LocalStack edge URL for AWS API emulation."
  type        = string
  default     = "http://localhost:4566"
}

variable "payment_dlq_name" {
  description = "Dead-letter queue for failed payment request processing."
  type        = string
  default     = "payment-dlq"
}

variable "payment_requests_queue_name" {
  description = "Main queue for inbound payment requests."
  type        = string
  default     = "payment-requests"
}

variable "audit_logs_bucket_name" {
  description = "S3 bucket for immutable payment audit objects."
  type        = string
  default     = "payment-audit-logs"
}