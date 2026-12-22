#
# Copyright (c) 2026, The Latte Project
#
# Licensed under the MIT License. See LICENSE in the project root for full license text.
#
# One EC2 instance for running the benchmark suite, in a network of its own so that `tofu destroy` removes everything
# this creates. bench.sh in this directory drives it; see the usage at the top of that file.
#

terraform {
  required_version = ">= 1.6"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = ">= 5.0"
    }
  }
}

# --- Inputs ---

variable "ami_name" {
  description = "Name pattern of the Canonical AMI to boot. Ubuntu is used because its arm64 build runs on the first-generation Graviton CPU in the A1 family."
  type        = string
  default     = "ubuntu/images/hvm-ssd-gp3/ubuntu-noble-24.04-arm64-server-*"
}

variable "availability_zone" {
  description = "Availability zone to launch in. Empty picks the first zone in the region that offers the instance type."
  type        = string
  default     = ""
}

variable "instance_type" {
  description = "Instance type to benchmark on. Must be arm64 to match the default AMI."
  type        = string
  default     = "a1.metal"
}

variable "max_lifetime_hours" {
  description = "Hours after boot at which the instance shuts itself down and terminates, whether or not the run finished. Caps the cost of an instance nobody tore down."
  type        = number
  default     = 8
}

variable "public_key" {
  description = "SSH public key allowed to log in as the ubuntu user. bench.sh generates one and passes it."
  type        = string
}

variable "region" {
  description = "AWS region to launch in."
  type        = string
  default     = "us-east-1"
}

variable "root_volume_gb" {
  description = "Size of the root volume. Holds the JDK, the build caches, and the seven server builds."
  type        = number
  default     = 50
}

variable "ssh_cidr" {
  description = "CIDR block allowed to reach port 22. bench.sh passes the caller's public address as a /32."
  type        = string
}

# --- Provider ---

provider "aws" {
  region = var.region

  default_tags {
    tags = {
      Project = "latte-http-benchmarks"
    }
  }
}

# --- Lookups ---

data "aws_ami" "ubuntu" {
  most_recent = true
  owners      = ["099720109477"] # Canonical

  filter {
    name   = "name"
    values = [var.ami_name]
  }

  filter {
    name   = "architecture"
    values = ["arm64"]
  }

  filter {
    name   = "virtualization-type"
    values = ["hvm"]
  }
}

# An instance type is not offered in every zone of a region, so the subnet goes in one that has it.
data "aws_ec2_instance_type_offerings" "zones" {
  location_type = "availability-zone"

  filter {
    name   = "instance-type"
    values = [var.instance_type]
  }
}

locals {
  name = "latte-http-benchmarks"
  zone = var.availability_zone != "" ? var.availability_zone : sort(data.aws_ec2_instance_type_offerings.zones.locations)[0]
}

# --- Network ---

resource "aws_vpc" "benchmark" {
  cidr_block           = "10.42.0.0/16"
  enable_dns_hostnames = true
  enable_dns_support   = true

  tags = {
    Name = local.name
  }
}

resource "aws_internet_gateway" "benchmark" {
  vpc_id = aws_vpc.benchmark.id

  tags = {
    Name = local.name
  }
}

resource "aws_subnet" "benchmark" {
  vpc_id                  = aws_vpc.benchmark.id
  availability_zone       = local.zone
  cidr_block              = "10.42.0.0/24"
  map_public_ip_on_launch = true

  tags = {
    Name = local.name
  }
}

resource "aws_route_table" "benchmark" {
  vpc_id = aws_vpc.benchmark.id

  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.benchmark.id
  }

  tags = {
    Name = local.name
  }
}

resource "aws_route_table_association" "benchmark" {
  route_table_id = aws_route_table.benchmark.id
  subnet_id      = aws_subnet.benchmark.id
}

# SSH in from one address, anything out. The load generator and the servers talk over loopback, so no benchmark port is
# opened.
resource "aws_security_group" "benchmark" {
  name_prefix = "${local.name}-"
  description = "SSH from the benchmark operator"
  vpc_id      = aws_vpc.benchmark.id

  ingress {
    description = "SSH"
    cidr_blocks = [var.ssh_cidr]
    from_port   = 22
    protocol    = "tcp"
    to_port     = 22
  }

  egress {
    description = "All outbound, for package and dependency downloads"
    cidr_blocks = ["0.0.0.0/0"]
    from_port   = 0
    protocol    = "-1"
    to_port     = 0
  }

  tags = {
    Name = local.name
  }
}

# --- Instance ---

resource "aws_key_pair" "benchmark" {
  key_name_prefix = "${local.name}-"
  public_key      = var.public_key
}

resource "aws_instance" "benchmark" {
  ami                         = data.aws_ami.ubuntu.id
  associate_public_ip_address = true
  instance_type               = var.instance_type
  key_name                    = aws_key_pair.benchmark.key_name
  subnet_id                   = aws_subnet.benchmark.id
  vpc_security_group_ids      = [aws_security_group.benchmark.id]

  # The shutdown that user-data.sh schedules then terminates the instance instead of leaving it stopped.
  instance_initiated_shutdown_behavior = "terminate"

  user_data = templatefile("${path.module}/user-data.sh", {
    max_lifetime_minutes = var.max_lifetime_hours * 60
  })
  user_data_replace_on_change = true

  metadata_options {
    http_tokens = "required"
  }

  root_block_device {
    delete_on_termination = true
    volume_size           = var.root_volume_gb
    volume_type           = "gp3"
  }

  # A newer AMI published while a run is in progress must not replace the instance on the next apply.
  lifecycle {
    ignore_changes = [ami]
  }

  tags = {
    Name = local.name
  }

  depends_on = [aws_route_table_association.benchmark]
}

# --- Outputs ---

output "ami_id" {
  value = aws_instance.benchmark.ami
}

output "availability_zone" {
  value = aws_instance.benchmark.availability_zone
}

output "instance_id" {
  value = aws_instance.benchmark.id
}

output "instance_type" {
  value = aws_instance.benchmark.instance_type
}

output "max_lifetime_hours" {
  value = var.max_lifetime_hours
}

output "public_ip" {
  value = aws_instance.benchmark.public_ip
}
