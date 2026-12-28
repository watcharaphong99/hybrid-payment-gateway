resource "aws_sqs_queue" "payment_dlq" {
  name = var.payment_dlq_name
}

resource "aws_sqs_queue" "payment_requests" {
  name                       = var.payment_requests_queue_name
  visibility_timeout_seconds = 30
  receive_wait_time_seconds  = 10

  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.payment_dlq.arn
    maxReceiveCount     = 3
  })
}