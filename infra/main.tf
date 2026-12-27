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

resource "aws_dynamodb_table" "matches" {
  name         = "phiggy-matches"
  billing_mode = "PAY_PER_REQUEST"
  hash_key     = "matchId"

  dynamic "attribute" {
    for_each = ["matchId", "adultUsername", "childUsername", "createdAtISO"]
    content {
      name = attribute.value
      type = "S"
    }
  }

  global_secondary_index {
    name            = "by-adult"
    hash_key        = "adultUsername"
    range_key       = "createdAtISO"
    projection_type = "ALL"
  }

  global_secondary_index {
    name            = "by-child"
    hash_key        = "childUsername"
    range_key       = "createdAtISO"
    projection_type = "ALL"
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
        Action   = ["dynamodb:GetItem", "dynamodb:PutItem", "dynamodb:UpdateItem", "dynamodb:Query", "dynamodb:Scan"]
        Resource = [aws_dynamodb_table.matches.arn, "${aws_dynamodb_table.matches.arn}/index/*"]
      },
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

resource "aws_cloudwatch_event_rule" "count_reminders" {
  name                = "phiggy-count-reminders"
  schedule_expression = "cron(0 13 * * ? *)"
}

resource "aws_cloudwatch_event_target" "count_reminders" {
  rule  = aws_cloudwatch_event_rule.count_reminders.name
  arn   = aws_lambda_function.api.arn
  input = jsonencode({ source = "phiggy.schedule", task = "count-reminders" })
}

resource "aws_lambda_permission" "count_reminders" {
  action        = "lambda:InvokeFunction"
  function_name = aws_lambda_function.api.function_name
  principal     = "events.amazonaws.com"
  source_arn    = aws_cloudwatch_event_rule.count_reminders.arn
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
    name                   = aws_cloudfront_distribution.web.domain_name
    zone_id                = "Z2FDTNDATAQYW2" # CloudFront global hosted zone
    evaluate_target_health = false
  }
}

resource "aws_route53_record" "bank_aaaa" {
  zone_id = data.aws_route53_zone.parent.zone_id
  name    = local.domain
  type    = "AAAA"
  alias {
    name                   = aws_cloudfront_distribution.web.domain_name
    zone_id                = "Z2FDTNDATAQYW2"
    evaluate_target_health = false
  }
}

# ---------- static web (privacy policy) ----------

provider "aws" {
  alias               = "us_e1"
  region              = "us-east-1"
  profile             = var.aws_profile
  allowed_account_ids = ["514723210267"]
}

resource "aws_acm_certificate" "web" {
  provider          = aws.us_e1
  domain_name       = local.domain
  validation_method = "DNS"
}

resource "aws_route53_record" "web_cert_validation" {
  for_each = {
    for dvo in aws_acm_certificate.web.domain_validation_options : dvo.domain_name => {
      name   = dvo.resource_record_name
      record = dvo.resource_record_value
      type   = dvo.resource_record_type
    }
  }
  allow_overwrite = true
  name            = each.value.name
  records         = [each.value.record]
  ttl             = 60
  type            = each.value.type
  zone_id         = data.aws_route53_zone.parent.zone_id
}

resource "aws_acm_certificate_validation" "web" {
  provider                = aws.us_e1
  certificate_arn         = aws_acm_certificate.web.arn
  validation_record_fqdns = [for r in aws_route53_record.web_cert_validation : r.fqdn]
}

resource "aws_s3_bucket" "web" {
  bucket = "phiggybank-web"
}

resource "aws_s3_bucket_public_access_block" "web" {
  bucket                  = aws_s3_bucket.web.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_object" "privacy" {
  for_each     = toset(["privacy", "privacy.html", "index", "index.html"])
  bucket       = aws_s3_bucket.web.id
  key          = each.value
  source       = "${path.module}/web/${startswith(each.value, "index") ? "index" : "privacy"}.html"
  content_type = "text/html"
  etag         = filemd5("${path.module}/web/${startswith(each.value, "index") ? "index" : "privacy"}.html")
}

# rewrite "/" -> "/index.html" (S3 REST origin has no index document)
resource "aws_cloudfront_function" "root_index" {
  name    = "phiggybank-root-index"
  runtime = "cloudfront-js-2.0"
  publish = true
  comment = "Serve index.html at the site root"
  code    = <<-EOT
function handler(event) {
    if (event.request.uri === "/") {
        event.request.uri = "/index.html";
    }
    return event.request;
}
EOT
}

resource "aws_cloudfront_origin_access_control" "web" {
  name                              = "phiggybank-web-oac"
  origin_access_control_origin_type = "s3"
  signing_behavior                  = "always"
  signing_protocol                  = "sigv4"
}

data "aws_iam_policy_document" "web_oac" {
  statement {
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["${aws_s3_bucket.web.arn}/*"]
    principals {
      type        = "Service"
      identifiers = ["cloudfront.amazonaws.com"]
    }
    condition {
      test     = "ArnLike"
      variable = "AWS:SourceArn"
      # account-wide pattern breaks the distribution<->policy dependency cycle
      values = ["arn:aws:cloudfront::514723210267:distribution/*"]
    }
  }
}

resource "aws_s3_bucket_policy" "web" {
  bucket = aws_s3_bucket.web.id
  policy = data.aws_iam_policy_document.web_oac.json
}

resource "aws_cloudfront_distribution" "web" {
  enabled     = true
  price_class = "PriceClass_100"
  aliases     = [local.domain]

  origin {
    domain_name              = aws_s3_bucket.web.bucket_regional_domain_name
    origin_id                = "s3"
    origin_access_control_id = aws_cloudfront_origin_access_control.web.id
  }

  origin {
    domain_name = "${aws_apigatewayv2_api.api.id}.execute-api.us-east-2.amazonaws.com"
    origin_id   = "api"
    custom_origin_config {
      http_port              = 80
      https_port             = 443
      origin_protocol_policy = "https-only"
      origin_ssl_protocols   = ["TLSv1.2"]
    }
  }

  ordered_cache_behavior {
    path_pattern           = "/"
    target_origin_id       = "s3"
    viewer_protocol_policy = "redirect-to-https"
    allowed_methods        = ["GET", "HEAD"]
    cached_methods         = ["GET", "HEAD"]
    compress               = true
    cache_policy_id        = "658327ea-f89d-4fab-a63d-7e88639e58f6" # CachingOptimized
    function_association {
      event_type   = "viewer-request"
      function_arn = aws_cloudfront_function.root_index.arn
    }
  }

  ordered_cache_behavior {
    path_pattern           = "/index*"
    target_origin_id       = "s3"
    viewer_protocol_policy = "redirect-to-https"
    allowed_methods        = ["GET", "HEAD"]
    cached_methods         = ["GET", "HEAD"]
    compress               = true
    cache_policy_id        = "658327ea-f89d-4fab-a63d-7e88639e58f6" # CachingOptimized
  }

  ordered_cache_behavior {
    path_pattern           = "/privacy*"
    target_origin_id       = "s3"
    viewer_protocol_policy = "redirect-to-https"
    allowed_methods        = ["GET", "HEAD"]
    cached_methods         = ["GET", "HEAD"]
    compress               = true
    cache_policy_id        = "658327ea-f89d-4fab-a63d-7e88639e58f6" # CachingOptimized
  }

  default_cache_behavior {
    target_origin_id         = "api"
    viewer_protocol_policy   = "redirect-to-https"
    allowed_methods          = ["DELETE", "GET", "HEAD", "OPTIONS", "PATCH", "POST", "PUT"]
    cached_methods           = ["GET", "HEAD"]
    compress                 = true
    cache_policy_id          = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad" # CachingDisabled
    origin_request_policy_id = "216adef6-5c7f-47e4-b989-5492eafa07d3" # Managed-AllViewer
  }

  viewer_certificate {
    acm_certificate_arn      = aws_acm_certificate_validation.web.certificate_arn
    ssl_support_method       = "sni-only"
    minimum_protocol_version = "TLSv1.2_2021"
  }

  restrictions {
    geo_restriction { restriction_type = "none" }
  }

  depends_on = [aws_s3_bucket_policy.web]
}
