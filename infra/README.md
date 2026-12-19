# Phiggy Bank backend

Use Bash, AWS CLI v2, Terraform 1.5+ and an authenticated
`russell-personal` profile with access to account 514723210267.
The public bytester.net hosted zone and regional wildcard certificate must already exist.
Lambda uses Python 3.13 and its bundled boto3. No dependency installation is needed.

## Bootstrap once

Run these commands only for missing state resources. Skip the creation block
if the bucket and lock table already exist with these settings. Keep both
outside the application state.

```bash
set -euo pipefail
cd /home/russell/phiggy-bank/infra
export AWS_PROFILE=russell-personal AWS_REGION=us-east-2
test "$(aws sts get-caller-identity --query Account --output text)" = 514723210267
bucket=phiggybank-terraform-state-514723210267
locks=phiggybank-terraform-locks

aws s3api create-bucket --bucket "$bucket" --create-bucket-configuration LocationConstraint=us-east-2
aws s3api put-public-access-block --bucket "$bucket" \
  --public-access-block-configuration BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true
aws s3api put-bucket-versioning --bucket "$bucket" --versioning-configuration Status=Enabled
aws s3api put-bucket-encryption --bucket "$bucket" \
  --server-side-encryption-configuration '{"Rules":[{"ApplyServerSideEncryptionByDefault":{"SSEAlgorithm":"AES256"}}]}'
aws s3api put-bucket-tagging --bucket "$bucket" \
  --tagging 'TagSet=[{Key=Project,Value=phiggy-bank},{Key=ManagedBy,Value=terraform}]'

aws dynamodb create-table --table-name "$locks" --billing-mode PAY_PER_REQUEST \
  --attribute-definitions AttributeName=LockID,AttributeType=S \
  --key-schema AttributeName=LockID,KeyType=HASH \
  --tags Key=Project,Value=phiggy-bank Key=ManagedBy,Value=terraform
aws dynamodb wait table-exists --table-name "$locks"
```

## Deploy

The S3 backend uses AWS_PROFILE directly. The provider uses the aws_profile
variable. Review the plan before confirming Terraform's apply prompt.

```bash
set -euo pipefail
cd /home/russell/phiggy-bank/infra
export AWS_PROFILE=russell-personal AWS_REGION=us-east-2
test "$(aws sts get-caller-identity --query Account --output text)" = 514723210267
terraform init -reconfigure
terraform validate
python3 -m py_compile lambda/app.py
terraform plan -var="aws_profile=$AWS_PROFILE"
terraform apply -var="aws_profile=$AWS_PROFILE"
```

The API base is https://phiggybank.bytester.net/api/v1. The HTTP API
$default stage throttles its catch-all route at 100 requests per second
with a burst of 100. AWS also enforces the shared regional account quota.
This module leaves other APIs' quotas unchanged.

## Runtime details

- Monetary responses use two-decimal strings. Successful transfers return
  `{transaction, balance}`, link changes return `{account}`, and logout and
  read-all return `{}`. The child overview shows ten recent transactions.
  History defaults to 50 and accepts limits from 1 through 1000.
- Full names are limited to 256 characters. Amounts must be below 10^24
  currency units and balances below 10^28 cents. Children can link up to
  97 distinct adults so an adult deposit fits DynamoDB's 100-action limit.
  A link edit can change at most 99 memberships at once. Concurrent edits
  can return 409. Refresh before retrying a conflict.
- SMS subscriptions are created with a phone-specific SNS filter at adult
  registration and retried on login. The API has no phone edit or removal
  endpoint. An adult without a phone receives in-app alerts only. SMS is
  best effort after the database commit. Pending confirmation, filter
  propagation, regional SMS sandbox restrictions, spending limits or sender
  registration requirements can delay or prevent delivery. Check the
  /aws/lambda/phiggybank-api log group for SNS failures.
- Notification queries and read-all traverse the full feed. Large histories
  can exceed Lambda response or execution limits. Check history before
  repeating a transfer after a timeout because the API has no idempotency key.
