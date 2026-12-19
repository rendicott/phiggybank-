locals {
  function = "phiggybank-api"
  domain   = "phiggybank.bytester.net"
  tables = {
    users         = "username"
    sessions      = "tokenHash"
    transactions  = "account"
    notifications = "recipient"
  }
}

resource "aws_dynamodb_table" "bank" {
  for_each     = local.tables
  name         = "phiggy-${each.key}"
  billing_mode = "PAY_PER_REQUEST"
  hash_key     = each.value
  range_key    = contains(["transactions", "notifications"], each.key) ? "createdAtISO" : null
  attribute {
    name = each.value
    type = "S"
  }
  dynamic "attribute" {
    for_each = contains(["transactions", "notifications"], each.key) ? ["createdAtISO"] : []
    content {
      name = attribute.value
      type = "S"
    }
  }
  dynamic "ttl" {
    for_each = each.key == "sessions" ? ["expiresAt"] : []
    content {
      attribute_name = ttl.value
      enabled        = true
    }
  }
}

resource "aws_sns_topic" "alerts" {
  name = "phiggy-adult-alerts"
}

resource "aws_cloudwatch_log_group" "api" {
  name              = "/aws/lambda/${local.function}"
  retention_in_days = 30
}

resource "aws_iam_role" "api" {
  name = local.function
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "lambda.amazonaws.com" }
      Action    = "sts:AssumeRole"
    }]
  })
}

resource "aws_iam_role_policy" "api" {
  role = aws_iam_role.api.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = concat([for table, actions in {
      users         = ["GetItem", "PutItem", "UpdateItem"]
      sessions      = ["GetItem", "PutItem", "DeleteItem"]
      notifications = ["Query", "PutItem", "UpdateItem"]
      transactions  = ["Query", "PutItem"]
      } : {
      Effect   = "Allow"
      Action   = [for action in actions : "dynamodb:${action}"]
      Resource = aws_dynamodb_table.bank[table].arn
      }], [
      {
        Effect   = "Allow"
        Action   = ["logs:CreateLogStream", "logs:PutLogEvents"]
        Resource = "${aws_cloudwatch_log_group.api.arn}:*"
      },
      {
        Effect   = "Allow"
        Action   = "sns:Publish"
        Resource = aws_sns_topic.alerts.arn
      },
      {
        Effect    = "Allow"
        Action    = "sns:Subscribe"
        Resource  = aws_sns_topic.alerts.arn
        Condition = { StringEquals = { "sns:Protocol" = "sms" } }
      }
    ])
  })
}

data "archive_file" "api" {
  type        = "zip"
  source_file = "${path.module}/lambda/app.py"
  output_path = "${path.module}/api.zip"
}

resource "aws_lambda_function" "api" {
  function_name    = local.function
  role             = aws_iam_role.api.arn
  runtime          = "python3.13"
  handler          = "app.handler"
  memory_size      = 256
  timeout          = 30
  filename         = data.archive_file.api.output_path
  source_code_hash = data.archive_file.api.output_base64sha256
  environment {
    variables = { TOPIC_ARN = aws_sns_topic.alerts.arn }
  }
  depends_on = [aws_iam_role_policy.api]
}

resource "aws_apigatewayv2_api" "api" {
  name          = local.function
  protocol_type = "HTTP"
}

resource "aws_apigatewayv2_integration" "api" {
  api_id                 = aws_apigatewayv2_api.api.id
  integration_type       = "AWS_PROXY"
  integration_uri        = aws_lambda_function.api.invoke_arn
  integration_method     = "POST"
  payload_format_version = "2.0"
}

resource "aws_apigatewayv2_route" "any" {
  api_id    = aws_apigatewayv2_api.api.id
  route_key = "$default"
  target    = "integrations/${aws_apigatewayv2_integration.api.id}"
}

resource "aws_apigatewayv2_stage" "live" {
  api_id      = aws_apigatewayv2_api.api.id
  name        = "$default"
  auto_deploy = true
  default_route_settings {
    throttling_rate_limit  = 100
    throttling_burst_limit = 100
  }
}

resource "aws_lambda_permission" "gateway" {
  action        = "lambda:InvokeFunction"
  function_name = aws_lambda_function.api.function_name
  principal     = "apigateway.amazonaws.com"
  source_arn    = "${aws_apigatewayv2_api.api.execution_arn}/$default/*"
}

resource "aws_apigatewayv2_domain_name" "bank" {
  domain_name = local.domain
  domain_name_configuration {
    certificate_arn = "arn:aws:acm:us-east-2:514723210267:certificate/4807207f-d92e-435e-960a-e99a9a11281f"
    endpoint_type   = "REGIONAL"
    security_policy = "TLS_1_2"
  }
}

resource "aws_apigatewayv2_api_mapping" "bank" {
  api_id      = aws_apigatewayv2_api.api.id
  domain_name = aws_apigatewayv2_domain_name.bank.id
  stage       = aws_apigatewayv2_stage.live.id
}

data "aws_route53_zone" "parent" {
  name         = "bytester.net."
  private_zone = false
}

resource "aws_route53_record" "bank" {
  zone_id = data.aws_route53_zone.parent.zone_id
  name    = local.domain
  type    = "A"
  alias {
    name                   = aws_apigatewayv2_domain_name.bank.domain_name_configuration[0].target_domain_name
    zone_id                = aws_apigatewayv2_domain_name.bank.domain_name_configuration[0].hosted_zone_id
    evaluate_target_health = false
  }
}
