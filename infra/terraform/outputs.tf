output "payment_dlq_url" {
  description = "URL of the payment dead-letter queue."
  value       = aws_sqs_queue.payment_dlq.url
}

output "payment_dlq_arn" {
  description = "ARN of the payment dead-letter queue."
  value       = aws_sqs_queue.payment_dlq.arn
}

output "payment_requests_queue_url" {
  description = "URL of the main payment requests queue."
  value       = aws_sqs_queue.payment_requests.url
}

output "payment_requests_queue_arn" {
  description = "ARN of the main payment requests queue."
  value       = aws_sqs_queue.payment_requests.arn
}

output "payment_audit_logs_bucket_name" {
  description = "Name of the payment audit logs S3 bucket."
  value       = aws_s3_bucket.payment_audit_logs.bucket
}

output "payment_audit_logs_bucket_arn" {
  description = "ARN of the payment audit logs S3 bucket."
  value       = aws_s3_bucket.payment_audit_logs.arn
}

output "edge_gateway_go_policy_arn" {
  description = "IAM policy ARN for edge-gateway-go."
  value       = aws_iam_policy.edge_gateway_go.arn
}

output "core_ledger_java_policy_arn" {
  description = "IAM policy ARN for core-ledger-java."
  value       = aws_iam_policy.core_ledger_java.arn
}