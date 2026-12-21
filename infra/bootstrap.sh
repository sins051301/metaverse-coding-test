#!/usr/bin/env bash
# EC2 가 처음 켜질 때 cloud-init 이 root 로 한 번 실행한다. 진행 기록: /var/log/cloud-init-output.log
set -euxo pipefail

if [ ! -f /swapfile ]; then
  fallocate -l ${swap_size} /swapfile
  chmod 600 /swapfile
  mkswap /swapfile
  swapon /swapfile
  echo '/swapfile none swap sw 0 0' >> /etc/fstab
fi

apt-get update
apt-get install -y ca-certificates curl git
install -m 0755 -d /etc/apt/keyrings
curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu $(. /etc/os-release && echo "$VERSION_CODENAME") stable" \
  > /etc/apt/sources.list.d/docker.list
apt-get update
apt-get install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
usermod -aG docker ubuntu
snap install aws-cli --classic

mkdir -p /var/lib/coding-test/judge

APP_DIR=/home/ubuntu/coding-test
git clone --branch ${branch} ${repository_url} "$APP_DIR"

IMDS_TOKEN=$(curl -fsS -X PUT http://169.254.169.254/latest/api/token -H 'X-aws-ec2-metadata-token-ttl-seconds: 60')
PUBLIC_IP=$(curl -fsS -H "X-aws-ec2-metadata-token: $IMDS_TOKEN" http://169.254.169.254/latest/meta-data/public-ipv4)
SITE_ADDRESS="$PUBLIC_IP.sslip.io"

# set -x 가 비밀값을 로그에 찍지 않게 .env 를 쓰는 동안만 끈다
set +x
umask 077
{
  echo "SITE_ADDRESS=$SITE_ADDRESS"
  echo "PUBLIC_URL=https://$SITE_ADDRESS"
  echo "COOKIE_SECURE=true"
  echo "DATABASE_HOST=${database_host}"
  /snap/bin/aws ssm get-parameters-by-path --region ${region} --path ${parameter_path} --with-decryption \
    --query 'Parameters[].[Name,Value]' --output text \
    | while IFS=$'\t' read -r name value; do echo "$${name##*/}=$value"; done
} > "$APP_DIR/.env"
umask 022
set -x

chown -R ubuntu:ubuntu "$APP_DIR"
cd "$APP_DIR"
# 저장소 주인이 ubuntu 라서 root 로 실행하면 deploy.sh 의 git 명령이 거부된다 (dubious ownership)
sudo -H -u ubuntu deploy/deploy.sh
