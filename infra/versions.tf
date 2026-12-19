terraform {
  required_version = ">= 1.5"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = ">= 5.0, < 7.0"
    }
    archive = {
      source  = "hashicorp/archive"
      version = "~> 2.4"
    }
  }
  backend "s3" {
    bucket         = "phiggybank-terraform-state-514723210267"
    key            = "phiggy-bank/terraform.tfstate"
    region         = "us-east-2"
    encrypt        = true
    dynamodb_table = "phiggybank-terraform-locks"
  }
}

variable "aws_profile" {
  type    = string
  default = "russell-personal"
}

provider "aws" {
  region              = "us-east-2"
  profile             = var.aws_profile
  allowed_account_ids = ["514723210267"]
  default_tags {
    tags = {
      Project   = "phiggy-bank"
      ManagedBy = "terraform"
    }
  }
}
