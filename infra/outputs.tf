output "public_ip" {
  value = aws_instance.server.public_ip
}

output "site_url" {
  value = "https://${aws_instance.server.public_ip}.sslip.io"
}

output "ssh_command" {
  value = "ssh -i ~/.ssh/coding-test-aws ubuntu@${aws_instance.server.public_ip}"
}

output "database_address" {
  value = aws_db_instance.main.address
}
