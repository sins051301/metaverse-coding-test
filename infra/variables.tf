variable "region" {
  type    = string
  default = "ap-northeast-2"
}

variable "instance_type" {
  type    = string
  default = "t4g.medium"
}

variable "root_volume_size" {
  type    = number
  default = 20
}

variable "database_instance_class" {
  type    = string
  default = "db.t4g.micro"
}

variable "database_storage_size" {
  type    = number
  default = 20
}

variable "swap_size" {
  type    = string
  default = "2G"
}

variable "ssh_allowed_cidr" {
  type = string
}

variable "ssh_public_key_path" {
  type    = string
  default = "~/.ssh/coding-test-aws.pub"
}

variable "repository_url" {
  type    = string
  default = "https://github.com/sins051301/metaverse-coding-test.git"
}

variable "branch" {
  type    = string
  default = "master"
}

variable "parameter_path" {
  type    = string
  default = "/coding-test/prod"
}
