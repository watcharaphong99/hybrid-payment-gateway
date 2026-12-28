data "aws_iam_policy_document" "edge_gateway_go" {
  statement {
    sid    = "SendPaymentRequests"
    effect = "Allow"
    actions = [
      "sqs:SendMessage",
    ]
    resources = [
      aws_sqs_queue.payment_requests.arn,
    ]
  }
}

resource "aws_iam_policy" "edge_gateway_go" {
  name        = "edge-gateway-go-payment-requests-send"
  description = "Allow edge-gateway-go to publish payment requests to SQS."
  policy      = data.aws_iam_policy_document.edge_gateway_go.json
}

resource "aws_iam_user" "edge_gateway_go" {
  name = "edge-gateway-go"
}

resource "aws_iam_user_policy_attachment" "edge_gateway_go" {
  user       = aws_iam_user.edge_gateway_go.name
  policy_arn = aws_iam_policy.edge_gateway_go.arn
}

data "aws_iam_policy_document" "core_ledger_java" {
  statement {
    sid    = "ConsumePaymentRequests"
    effect = "Allow"
    actions = [
      "sqs:ReceiveMessage",
      "sqs:DeleteMessage",
      "sqs:GetQueueAttributes",
    ]
    resources = [
      aws_sqs_queue.payment_requests.arn,
    ]
  }

  statement {
    sid    = "ObservePaymentDlq"
    effect = "Allow"
    actions = [
      "sqs:GetQueueAttributes",
    ]
    resources = [
      aws_sqs_queue.payment_dlq.arn,
    ]
  }

  statement {
    sid    = "WriteAuditLogs"
    effect = "Allow"
    actions = [
      "s3:PutObject",
    ]
    resources = [
      "${aws_s3_bucket.payment_audit_logs.arn}/*",
    ]
  }

  statement {
    sid    = "ListAuditLogs"
    effect = "Allow"
    actions = [
      "s3:ListBucket",
    ]
    resources = [
      aws_s3_bucket.payment_audit_logs.arn,
    ]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["audits/*"]
    }
  }
}

resource "aws_iam_policy" "core_ledger_java" {
  name        = "core-ledger-java-payment-consumer"
  description = "Allow core-ledger-java to consume payment requests and write audit logs."
  policy      = data.aws_iam_policy_document.core_ledger_java.json
}

resource "aws_iam_user" "core_ledger_java" {
  name = "core-ledger-java"
}

resource "aws_iam_user_policy_attachment" "core_ledger_java" {
  user       = aws_iam_user.core_ledger_java.name
  policy_arn = aws_iam_policy.core_ledger_java.arn
}