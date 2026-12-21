#!/usr/bin/env bash
# 블루그린 배포 (docs/deployment.md "블루그린 배포").
#   deploy/deploy.sh            새 커밋을 쉬고 있는 색에 띄우고, 헬스 체크가 통과하면 트래픽을 넘긴 뒤 이전 색을 내린다
#   deploy/deploy.sh rollback   직전 색(내려가 있지만 컨테이너·이미지·프론트 폴더가 남아 있음)으로 되돌린다
#
# 서버의 authorized_keys 에 등록한 배포 키가 이 스크립트만 실행하게 묶여 있다 (docs/deployment.md 3-3).
# git pull 은 authorized_keys 의 command 에서 먼저 하므로, 여기서는 이미 새 코드로 받아진 상태다.
set -euo pipefail

cd "$(dirname "$0")/.."

ENV_FILE=${ENV_FILE:-.env}
STATE_DIR=.deploy
STATE_FILE=$STATE_DIR/state.env
FRONTEND_DIR=$STATE_DIR/frontend

mkdir -p "$STATE_DIR/caddy" "$FRONTEND_DIR"
[ -f "$STATE_FILE" ] || printf 'ACTIVE_COLOR=\nBACKEND_BLUE_IMAGE=\nBACKEND_GREEN_IMAGE=\n' > "$STATE_FILE"
# shellcheck source=/dev/null
. "$STATE_FILE"

compose() {
	docker compose -f compose.prod.yaml --env-file "$ENV_FILE" --env-file "$STATE_FILE" "$@"
}

other_color() {
	if [ "$1" = blue ]; then echo green; else echo blue; fi
}

save_state() {
	printf 'ACTIVE_COLOR=%s\nBACKEND_BLUE_IMAGE=%s\nBACKEND_GREEN_IMAGE=%s\n' \
		"$ACTIVE_COLOR" "$BACKEND_BLUE_IMAGE" "$BACKEND_GREEN_IMAGE" > "$STATE_FILE.tmp"
	mv "$STATE_FILE.tmp" "$STATE_FILE"
}

set_image() {
	if [ "$1" = blue ]; then BACKEND_BLUE_IMAGE=$2; else BACKEND_GREEN_IMAGE=$2; fi
}

# from 색이 직접 빌드한 assets 를 다른 색 폴더에 복사한다: 전환 전에 열어 둔 탭이 옛 JS 조각을 나중에 요청해도 404 가 나지 않게.
# 이름에 내용 해시가 붙어 겹치지 않는다. 받는 쪽의 .own-assets 는 그대로 둬서 한 세대 것만 옮겨지고 쌓이지 않는다.
# 열어 둔 탭을 위한 보조라 복사가 실패해도 배포·롤백은 계속한다
copy_own_assets() {
	local from=$1 to_dir=$2
	[ -f "$FRONTEND_DIR/$from/.own-assets" ] || return 0
	while read -r asset; do
		cp -n "$FRONTEND_DIR/$from/assets/$asset" "$to_dir/assets/" 2> /dev/null || true
	done < "$FRONTEND_DIR/$from/.own-assets"
}

# 프론트 빌드 결과를 .deploy/frontend/<색> 에 넣는다. 사용자는 아직 다른 색 폴더를 보고 있다
build_frontend() {
	local color=$1 tag=$2 container
	docker build -q -t "coding-test/frontend-build:$tag" frontend > /dev/null
	rm -rf "$FRONTEND_DIR/$color.new"
	mkdir -p "$FRONTEND_DIR/$color.new"
	container=$(docker create "coding-test/frontend-build:$tag")
	docker cp -q "$container:/workspace/dist/." "$FRONTEND_DIR/$color.new"
	docker rm "$container" > /dev/null
	docker rmi "coding-test/frontend-build:$tag" > /dev/null
	(cd "$FRONTEND_DIR/$color.new/assets" && ls > ../.own-assets)
	[ -n "$ACTIVE_COLOR" ] && copy_own_assets "$ACTIVE_COLOR" "$FRONTEND_DIR/$color.new"
	rm -rf "$FRONTEND_DIR/$color"
	mv "$FRONTEND_DIR/$color.new" "$FRONTEND_DIR/$color"
}

point_caddy_to() {
	printf 'import /etc/caddy/site.caddy %s\n' "$1" > "$STATE_DIR/caddy/active.caddy.tmp"
	mv "$STATE_DIR/caddy/active.caddy.tmp" "$STATE_DIR/caddy/active.caddy"
}

# 쉬고 있는 색을 띄우고 헬스 체크가 통과할 때까지 기다린다. 실패하면 그 색을 내리고 멈춘다 (지금 색은 그대로 서비스 중)
start_and_wait() {
	local color=$1
	if ! compose up -d --no-deps --wait --wait-timeout 240 "backend-$color"; then
		compose logs --tail 100 "backend-$color" || true
		compose stop "backend-$color" || true
		echo "backend-$color 가 준비되지 않아 배포를 멈춥니다. 지금 서비스 중인 색: ${ACTIVE_COLOR:-없음}" >&2
		exit 1
	fi
}

# 트래픽을 넘긴다. caddy reload 는 Caddy 를 재시작하지 않고 설정만 바꾼다: 진행 중인 HTTP 요청은 끝까지 가고,
# WebSocket(라운지)은 끊겨 클라이언트가 다시 연결하면서 새 색에 붙는다
switch_to() {
	local color=$1 previous=$ACTIVE_COLOR
	point_caddy_to "$color"
	if ! compose exec -T caddy caddy reload --config /etc/caddy/Caddyfile --adapter caddyfile; then
		[ -n "$previous" ] && point_caddy_to "$previous"
		compose stop "backend-$color" || true
		echo "caddy reload 실패. 트래픽은 ${previous:-없음} 에 그대로 있습니다" >&2
		exit 1
	fi
	ACTIVE_COLOR=$color
	save_state
}

# 이전 색을 내린다. 종료 신호를 받은 backend 는 진행 중인 HTTP 요청을 끝내고(server.shutdown=graceful) 내려간다.
# 컨테이너는 지우지 않고 멈추기만 해서 rollback 때 다시 켠다
stop_color() {
	compose stop "backend-$1"
}

remove_unused_images() {
	docker image ls coding-test/backend --format '{{.Repository}}:{{.Tag}}' | while read -r image; do
		if [ "$image" != "$BACKEND_BLUE_IMAGE" ] && [ "$image" != "$BACKEND_GREEN_IMAGE" ]; then
			docker rmi "$image" > /dev/null || true
		fi
	done
	docker image prune -f > /dev/null
}

deploy() {
	local tag target previous
	tag=$(git rev-parse --short HEAD)
	target=blue
	[ -n "$ACTIVE_COLOR" ] && target=$(other_color "$ACTIVE_COLOR")
	previous=$ACTIVE_COLOR
	echo "배포 $tag: ${previous:-처음} → $target"

	docker build -q -f docker/judge/java.Dockerfile -t coding-test/judge-java docker/judge > /dev/null
	docker build -q -f docker/judge/javascript.Dockerfile -t coding-test/judge-javascript docker/judge > /dev/null
	docker build -q -t "coding-test/backend:$tag" backend > /dev/null
	build_frontend "$target" "$tag"

	set_image "$target" "coding-test/backend:$tag"
	save_state
	# DATABASE_HOST 가 있으면 DB 가 서버 밖(RDS)에 있으므로 mysql 컨테이너를 띄우지 않는다
	if ! grep -q '^DATABASE_HOST=.' "$ENV_FILE"; then
		compose up -d --wait mysql
	fi
	start_and_wait "$target"

	if [ -z "$previous" ]; then
		# 처음(또는 블루그린 이전 구성에서 넘어올 때): Caddy 를 새 구성(공식 이미지 + 색 폴더)으로 만들고, 이전 구성의 backend 컨테이너를 지운다.
		# 이때만 Caddy 가 다시 만들어져 몇 초 끊긴다
		point_caddy_to "$target"
		ACTIVE_COLOR=$target
		save_state
		compose up -d --no-deps --remove-orphans caddy prometheus
	else
		compose up -d --no-deps caddy prometheus
		switch_to "$target"
		stop_color "$previous"
	fi
	remove_unused_images
	echo "완료: $ACTIVE_COLOR 서비스 중"
}

rollback() {
	local target
	[ -n "$ACTIVE_COLOR" ] || { echo "배포 기록이 없습니다" >&2; exit 1; }
	target=$(other_color "$ACTIVE_COLOR")
	if [ "$target" = blue ]; then [ -n "$BACKEND_BLUE_IMAGE" ]; else [ -n "$BACKEND_GREEN_IMAGE" ]; fi || { echo "되돌릴 $target 이 없습니다" >&2; exit 1; }
	[ -d "$FRONTEND_DIR/$target" ] || { echo "$target 프론트 폴더가 없습니다" >&2; exit 1; }
	echo "롤백: $ACTIVE_COLOR → $target"
	local previous=$ACTIVE_COLOR
	start_and_wait "$target"
	copy_own_assets "$previous" "$FRONTEND_DIR/$target"
	switch_to "$target"
	stop_color "$previous"
	echo "완료: $ACTIVE_COLOR 서비스 중"
}

case "${1:-}" in
	"") deploy ;;
	rollback) rollback ;;
	*) echo "사용법: deploy/deploy.sh [rollback]" >&2; exit 2 ;;
esac
