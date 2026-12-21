resource "aws_security_group" "database" {
  name        = "coding-test-database"
  description = "coding-test MySQL (RDS)"
  vpc_id      = data.aws_vpc.default.id
}

resource "aws_vpc_security_group_ingress_rule" "mysql" {
  security_group_id            = aws_security_group.database.id
  description                  = "MySQL from the web server only"
  ip_protocol                  = "tcp"
  from_port                    = 3306
  to_port                      = 3306
  referenced_security_group_id = aws_security_group.server.id
}

# ephemeral 과 _wo 인자만 거치므로 비밀번호가 terraform.tfstate 에 남지 않는다
ephemeral "random_password" "database" {
  length  = 32
  special = false
}

resource "aws_ssm_parameter" "database_password" {
  name             = "${var.parameter_path}/DATABASE_PASSWORD"
  type             = "SecureString"
  value_wo         = ephemeral.random_password.database.result
  value_wo_version = 1
}

# random_password 는 실행할 때마다 새 값이라, RDS 에는 SSM 에 실제로 저장된 값을 읽어 넣는다
ephemeral "aws_ssm_parameter" "database_password" {
  arn = aws_ssm_parameter.database_password.arn
}

resource "aws_db_instance" "main" {
  identifier     = "coding-test"
  engine         = "mysql"
  engine_version = "8.4"
  instance_class = var.database_instance_class

  db_name             = "coding_test"
  username            = "coding_test"
  password_wo         = ephemeral.aws_ssm_parameter.database_password.value
  password_wo_version = 1

  storage_type      = "gp3"
  allocated_storage = var.database_storage_size
  storage_encrypted = true

  vpc_security_group_ids = [aws_security_group.database.id]
  publicly_accessible    = false
  multi_az               = false

  backup_retention_period   = 7
  deletion_protection       = false
  skip_final_snapshot       = false
  final_snapshot_identifier = "coding-test-final"
}
