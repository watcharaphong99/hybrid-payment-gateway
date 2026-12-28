resource "aws_s3_bucket" "payment_audit_logs" {
  bucket = var.audit_logs_bucket_name
}

resource "aws_s3_bucket_versioning" "payment_audit_logs" {
  bucket = aws_s3_bucket.payment_audit_logs.id

  versioning_configuration {
    status = "Enabled"
  }
}