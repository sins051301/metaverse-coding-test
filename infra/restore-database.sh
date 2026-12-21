#!/usr/bin/env bash
# RDS 를 과거 시각으로 되돌린다 (docs/deployment.md 3-7). 내 PC 에서 실행한다.
#   infra/restore-database.sh                         되돌릴 수 있는 시간 범위를 보여 준다
#   infra/restore-database.sh "2026-12-21 15:29:59"   그 시각(한국 시간)으로 되돌린다
set -euo pipefail
cd "$(dirname "$0")"

DATABASE=coding-test
SSH_KEY=${SSH_KEY:-$HOME/.ssh/coding-test-aws}
export AWS_DEFAULT_REGION=${AWS_DEFAULT_REGION:-ap-northeast-2}

korean_time() { TZ=KST-9 date -d "$1" '+%Y-%m-%d %H:%M:%S'; }
step() { printf '\n[%02d:%02d] %s\n' $((SECONDS / 60)) $((SECONDS % 60)) "$1"; }
confirm() {
	local answer
	read -r -p "$1 (yes 입력): " answer
	[ "$answer" = yes ]
}
describe() { aws rds describe-db-instances --db-instance-identifier "$1" --query "DBInstances[0].$2" --output text; }
on_server() { ssh -i "$SSH_KEY" -o BatchMode=yes -o ConnectTimeout=10 -o StrictHostKeyChecking=accept-new "ubuntu@$SERVER" "$@"; }

read -r EARLIEST LATEST < <(aws rds describe-db-instance-automated-backups --db-instance-identifier "$DATABASE" \
	--query 'DBInstanceAutomatedBackups[0].RestoreWindow.[EarliestTime,LatestTime]' --output text | tr -d '\r')
echo "되돌릴 수 있는 시간 (한국 시간): $(korean_time "$EARLIEST") ~ $(korean_time "$LATEST")"
[ $# -eq 1 ] || exit 0

RESTORE_AT=$(date -u -d "$1 +0900" +%Y-%m-%dT%H:%M:%SZ)
if [ "$(date -d "$RESTORE_AT" +%s)" -lt "$(date -d "$EARLIEST" +%s)" ] || [ "$(date -d "$RESTORE_AT" +%s)" -gt "$(date -d "$LATEST" +%s)" ]; then
	echo "$1 은 되돌릴 수 있는 시간이 아닙니다" >&2
	exit 1
fi

SERVER=$(terraform output -raw public_ip)
RUN=$(date +%Y%m%d%H%M%S)
RESTORED=$DATABASE-restored-$RUN
OLD=$DATABASE-old-$RUN

# 서버 안에서 두 DB 의 개수를 센다. 비밀번호는 서버 .env 에만 있고 되돌린 DB 도 같은 비밀번호를 쓴다
print_counts() {
	on_server bash -s -- "$1" <<-'REMOTE'
		cd ~/coding-test
		MYSQL_PWD=$(grep '^DATABASE_PASSWORD=' .env | cut -d= -f2- | tr -d '\r')
		export MYSQL_PWD
		docker run --rm -e MYSQL_PWD mysql:8.4 mysql --default-character-set=utf8mb4 -N -h "$1" -u coding_test coding_test -e "
			SELECT CONCAT('  유저 ', (SELECT COUNT(*) FROM users), ' / 문제 ', (SELECT COUNT(*) FROM problems),
			  ' / 제출 ', (SELECT COUNT(*) FROM submissions), ' / 마지막 제출 ',
			  COALESCE((SELECT MAX(created_at) + INTERVAL 9 HOUR FROM submissions), '없음'))" </dev/null
	REMOTE
}

# 이름이 바뀌는 동안에는 새 이름으로 조회되지 않으므로 aws rds wait 대신 직접 기다린다
rename_database() {
	aws rds modify-db-instance --db-instance-identifier "$1" --new-db-instance-identifier "$2" --apply-immediately > /dev/null
	local attempt
	for attempt in $(seq 1 120); do
		if [ "$(describe "$2" DBInstanceStatus 2> /dev/null | tr -d '\r')" = available ]; then return 0; fi
		sleep "${POLL_SECONDS:-10}"
	done
	echo "$1 → $2 이름 변경이 끝나지 않았습니다" >&2
	return 1
}

STAGE=before-stop
BACKENDS=
finish() {
	local code=$?
	[ $code -eq 0 ] && return
	case $STAGE in
		stopped)
			echo "되돌리기를 멈추고 원래 DB 로 backend 를 다시 켭니다" >&2
			on_server "docker start $BACKENDS" > /dev/null || echo "backend 를 켜지 못했습니다. 서버에서 직접: docker start $BACKENDS" >&2
			echo "만들던 DB 가 있으면 지우세요: aws rds delete-db-instance --db-instance-identifier $RESTORED --skip-final-snapshot" >&2
			;;
		renaming)
			echo "DB 이름을 바꾸다 멈췄습니다. backend 는 꺼져 있습니다. 콘솔에서 $DATABASE, $RESTORED, $OLD 중 무엇이 있는지 보고" >&2
			echo "쓸 DB 의 이름을 $DATABASE 로 맞춘 뒤 서버에서: docker start $BACKENDS" >&2
			;;
		switched)
			echo "DB 는 되돌렸지만 마무리를 못 했습니다. 서버의 backend 로그와 Terraform 상태를 확인하세요 (옛 DB: $OLD)" >&2
			;;
	esac
}
trap finish EXIT

echo "$1 뒤에 들어온 데이터는 사라지고, 끝날 때까지 서비스가 멈춥니다."
confirm "되돌릴까요?" || exit 1
SECONDS=0

step "backend 를 멈춥니다"
BACKENDS=$(on_server "docker ps --format '{{.Names}}' | grep -- '-backend-'" | tr -d '\r' | tr '\n' ' ')
STAGE=stopped
on_server "docker stop $BACKENDS" > /dev/null

step "$1 시점의 DB 를 만듭니다 ($RESTORED)"
SECURITY_GROUP=$(describe "$DATABASE" 'VpcSecurityGroups[0].VpcSecurityGroupId' | tr -d '\r')
aws rds restore-db-instance-to-point-in-time --source-db-instance-identifier "$DATABASE" --target-db-instance-identifier "$RESTORED" \
	--restore-time "$RESTORE_AT" --vpc-security-group-ids "$SECURITY_GROUP" --no-publicly-accessible --no-multi-az \
	--tags Key=Project,Value=coding-test Key=ManagedBy,Value=terraform > /dev/null
aws rds wait db-instance-available --db-instance-identifier "$RESTORED"

step "데이터를 비교합니다"
echo "지금 DB"
print_counts "$(describe "$DATABASE" Endpoint.Address | tr -d '\r')"
echo "되돌린 DB"
print_counts "$(describe "$RESTORED" Endpoint.Address | tr -d '\r')"
confirm "되돌린 DB 로 바꿀까요?" || exit 1

step "되돌린 DB 가 원래 주소를 이어받습니다"
STAGE=renaming
rename_database "$DATABASE" "$OLD"
rename_database "$RESTORED" "$DATABASE"
STAGE=switched

step "backend 를 켭니다"
on_server "docker start $BACKENDS" > /dev/null
SITE=$(terraform output -raw site_url)
for attempt in $(seq 1 60); do
	if [ "$(curl -s -m 5 -o /dev/null -w '%{http_code}' "$SITE/api/problems")" = 200 ]; then break; fi
	[ "$attempt" -lt 60 ] || { echo "사이트가 응답하지 않습니다" >&2; exit 1; }
	sleep "${POLL_SECONDS:-3}"
done
step "서비스가 돌아왔습니다"

terraform state rm aws_db_instance.main > /dev/null
terraform import -input=false aws_db_instance.main "$DATABASE" > /dev/null
echo "Terraform 상태가 새 DB 를 가리킵니다"
echo "옛 DB 는 $OLD 로 남아 요금이 나옵니다. 확인이 끝나면 지우세요:"
echo "  aws rds delete-db-instance --region $AWS_DEFAULT_REGION --db-instance-identifier $OLD --skip-final-snapshot"
