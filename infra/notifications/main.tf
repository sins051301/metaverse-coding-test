# 서버(EC2)·DB(RDS)가 켜지고 꺼질 때 메일을 보낸다. 끈 줄 알고 요금이 계속 나오는 일을 막으려는 것이다.
# infra/ 와 상태를 나눈 이유: 같이 두면 terraform destroy 때 알림이 먼저 지워져 "꺼졌다"는 메일이 오지 않는다.
# Terraform 명령이 아니라 실제 상태 변화를 보므로 콘솔에서 켜고 꺼도 메일이 온다. 이 리전의 모든 EC2·RDS 가 대상이다.
terraform {
  required_version = ">= 1.11"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
  }
}

provider "aws" {
  region = "ap-northeast-2"

  default_tags {
    tags = {
      Project   = "coding-test"
      ManagedBy = "terraform"
    }
  }
}

variable "notification_email" {
  description = "알림을 받을 메일 주소. 저장소가 공개라 terraform.tfvars(git 제외)에만 적는다"
  type        = string
}

locals {
  ec2 = {
    source      = "aws.ec2"
    detail_type = "EC2 Instance State-change Notification"
    paths       = { target = "$.detail.instance-id", status = "$.detail.state", time = "$.time" }
  }
  rds = {
    source      = "aws.rds"
    detail_type = "RDS DB Instance Event"
    paths       = { target = "$.detail.SourceIdentifier", status = "$.detail.Message", time = "$.time" }
  }

  rules = {
    ec2-on = {
      service = local.ec2
      detail  = { state = ["running"] }
      message = "[켜짐] 서버(EC2)가 켜졌습니다. 지금부터 요금이 나옵니다."
    }
    ec2-off = {
      service = local.ec2
      detail  = { state = ["terminated"] }
      message = "[꺼짐] 서버(EC2)가 삭제됐습니다."
    }
    ec2-stopped = {
      service = local.ec2
      detail  = { state = ["stopped"] }
      message = "[멈춤] 서버(EC2)가 멈췄습니다. 삭제된 것이 아니라서 디스크와 고정 IP 요금은 계속 나옵니다."
    }
    # 0005 생성, 0019 시점 복원, 0043 스냅샷 복원, 0088 다시 시작
    rds-on = {
      service = local.rds
      detail  = { EventID = ["RDS-EVENT-0005", "RDS-EVENT-0019", "RDS-EVENT-0043", "RDS-EVENT-0088"] }
      message = "[켜짐] DB(RDS)가 켜졌습니다. 지금부터 요금이 나옵니다."
    }
    rds-off = {
      service = local.rds
      detail  = { EventID = ["RDS-EVENT-0003"] }
      message = "[꺼짐] DB(RDS)가 삭제됐습니다. 최종 스냅샷을 남겼다면 스냅샷 보관료가 조금 나옵니다."
    }
    rds-stopped = {
      service = local.rds
      detail  = { EventID = ["RDS-EVENT-0087"] }
      message = "[멈춤] DB(RDS)가 멈췄습니다. 삭제된 것이 아니라서 디스크 요금은 계속 나오고, 7일 뒤 자동으로 다시 켜집니다."
    }
  }
}

resource "aws_sns_topic" "power" {
  name = "coding-test-power"
}

# 만들면 AWS 가 확인 메일을 보낸다. 메일의 Confirm subscription 을 눌러야 알림이 오기 시작한다
resource "aws_sns_topic_subscription" "email" {
  topic_arn = aws_sns_topic.power.arn
  protocol  = "email"
  endpoint  = var.notification_email
}

resource "aws_cloudwatch_event_rule" "power" {
  for_each = local.rules

  name = "coding-test-${each.key}"
  event_pattern = jsonencode({
    source      = [each.value.service.source]
    detail-type = [each.value.service.detail_type]
    detail      = each.value.detail
  })
}

resource "aws_cloudwatch_event_target" "email" {
  for_each = local.rules

  rule = aws_cloudwatch_event_rule.power[each.key].name
  arn  = aws_sns_topic.power.arn

  input_transformer {
    input_paths = each.value.service.paths
    # jsonencode 는 < > 를 \u003c 로 바꿔 자리 표시가 깨지므로 문자열로 직접 쓴다
    input_template = "\"${each.value.message}\\n\\n대상: <target>\\n상태: <status>\\n시각(UTC): <time>\""
  }
}

data "aws_iam_policy_document" "publish" {
  statement {
    actions   = ["sns:Publish"]
    resources = [aws_sns_topic.power.arn]

    principals {
      type        = "Service"
      identifiers = ["events.amazonaws.com"]
    }

    condition {
      test     = "ArnEquals"
      variable = "aws:SourceArn"
      values   = [for rule in aws_cloudwatch_event_rule.power : rule.arn]
    }
  }
}

resource "aws_sns_topic_policy" "power" {
  arn    = aws_sns_topic.power.arn
  policy = data.aws_iam_policy_document.publish.json
}
