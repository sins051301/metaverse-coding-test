# 배포 설계

> 작성: 2026-11-17. 배포 파일: `compose.prod.yaml`, `backend/Dockerfile`, `frontend/Dockerfile`, `deploy/caddy/`, `deploy/deploy.sh`, `deploy/.env.example`. 2026-12-03 블루그린 배포로 바꿈 (3-6)

## 1. 한눈에 보기

```
브라우저 ── https://도메인 ──> [Caddy :443]  (오라클 Ampere A1 서버 한 대, 4 OCPU / 24GB, 오사카)
                                  │
                ┌─────────────────┼──────────────────────────┐
                │ /api/* /ws      │ 그 외 모든 경로            │
                │ /oauth2/*       │ (SPA: 없는 경로는 index.html)│
                │ /login/oauth2/* │                            │
                ▼                 ▼                            │
   [backend-blue|green :8080]  /srv/frontend/<색> 정적 파일     │
     (서비스 중인 색 하나만 켜짐)  (Vite 빌드 결과)             │
           │        │                                          │
           │        └── /var/run/docker.sock ──> 호스트 Docker ──> 채점 컨테이너 (judge-java / judge-javascript)
           ▼
       [mysql :3306]  (외부에 포트를 열지 않음)
```

- 컨테이너: `caddy`(프론트 정적 파일 + 리버스 프록시 + HTTPS), `backend-blue`·`backend-green`(Spring Boot, 배포 때만 잠깐 둘 다 켜짐, 3-6), `mysql`, 모니터링용 `prometheus`(지표를 모아 Grafana Cloud 로 보냄, 3-5)
- 외부에 열린 포트는 Caddy 의 80·443 뿐이다. backend 8080, mysql 3306 은 compose 내부 네트워크에서만 보인다.
- 채점 컨테이너는 backend 가 호스트 Docker 에 요청해 **형제 컨테이너**로 띄운다.

## 2. 왜 이렇게 했나

### 2-1. 도메인 하나 + 리버스 프록시 (프론트·백엔드 같은 출처)

**결정**: 프론트와 백엔드를 `https://도메인` 하나에 두고, 경로로 나눠 Caddy 가 백엔드로 넘긴다.

**이유: 로그인 방식이 같은 출처를 전제로 한다.**

- 로그인 토큰은 `HttpOnly` + `SameSite=Lax` 쿠키다 (`AccessTokenCookie`). 자바스크립트가 토큰을 읽을 수 없어 XSS 로 토큰을 훔칠 수 없다.
- **CSRF 방어를 `SameSite=Lax` 에 맡기고 CSRF 토큰을 따로 두지 않았다** (`SecurityConfiguration`). 다른 사이트에서 보낸 POST 에는 쿠키가 붙지 않기 때문이다.
- 백엔드에는 CORS 설정이 없다. 같은 출처라 필요 없다.
- 라운지 WebSocket 은 핸드셰이크의 `Origin` 이 `app.frontend-url` 과 같을 때만 받는다 (README 10장).

프론트와 백엔드를 다른 주소에 두면 이 전제가 깨진다. 아래 2-2 에서 자세히 본다.

**같은 출처의 부가 효과**
- 프론트 코드에 백엔드 주소가 없다. API 는 `/api/...`, WebSocket 은 `wss://현재 호스트/ws` 로 부른다. 운영 빌드는 `frontend/.env.production` 의 `VITE_BACKEND_ORIGIN=` (빈 값) 이라 로그인 버튼도 `/oauth2/authorization/google` 로 간다.
- 로컬 개발도 같은 구조다. Vite 개발 서버가 `/api`, `/ws` 를 8080 으로 프록시한다 (`vite.config.ts`). 운영에서는 그 역할을 Caddy 가 한다.

**경로 나누기 주의점**
- `/login/callback` 은 **프론트 화면**(로그인 후 돌아오는 페이지)이고, `/login/oauth2/code/google` 은 **백엔드**(Google 이 인가 코드를 보내는 곳)다. 그래서 `/login/*` 전체가 아니라 `/login/oauth2/*` 만 백엔드로 보낸다.
- Swagger(`/swagger-ui`, `/v3/api-docs`)는 운영에서 일부러 열지 않았다. 필요하면 SSH 터널로 본다.

### 2-2. 왜 프론트를 Vercel 에 따로 두지 않았나

Vercel 은 프론트 배포에 흔히 쓰고 무료지만, 이 프로젝트에서는 얻는 것보다 바꿔야 할 것이 많다.

| 항목 | Vercel(프론트) + 오라클(백엔드) | 오라클 한 대 + Caddy (선택) |
|---|---|---|
| 출처 | `xxx.vercel.app` ↔ `api.도메인` 다른 사이트 | 같은 출처 |
| 로그인 쿠키 | 다른 사이트로 쿠키를 보내려면 `SameSite=None; Secure` 로 바꿔야 함. 그러면 **CSRF 방어가 사라져 CSRF 토큰을 새로 도입**해야 함 | 지금 그대로 (`Lax`) |
| CORS | `allowCredentials` + 허용 출처 설정 필요, 모든 요청에 사전 요청(OPTIONS) | 필요 없음 |
| WebSocket | Vercel 의 rewrite(프록시)는 WebSocket 업그레이드를 넘기지 못한다. 라운지는 결국 백엔드 주소로 직접 붙어야 해서 출처가 갈린다 | 같은 주소 `/ws` |
| 서드파티 쿠키 차단 | 브라우저(사파리 ITP 등)가 다른 사이트 쿠키를 막는 추세라, 커스텀 도메인 없이 `vercel.app` 을 쓰면 로그인이 깨질 위험 | 해당 없음 |
| 배포 단위 | 두 곳 (Vercel 빌드 + 서버 배포), 환경 변수도 두 곳 | `docker compose up` 한 번 |
| 비용 | 둘 다 무료 | 무료 (프론트는 정적 파일 몇 MB, 서버 부담 거의 없음) |
| 얻는 것 | 전 세계 CDN, PR 마다 미리보기 배포 | — |

- Vercel 에 커스텀 도메인(`app.도메인`)을 붙이고 백엔드를 `api.도메인` 에 두면 "같은 사이트(same-site)" 라 `Lax` 쿠키는 붙는다. 하지만 **출처(origin)는 여전히 달라** CORS 설정이 필요하고, WebSocket `Origin` 검사도 바꿔야 한다. 프론트 배포만 위해 인증·보안 설정을 바꾸는 셈이다.
- Vercel 의 장점인 CDN 은 사용자가 대부분 한국이고 서버가 오사카(왕복 약 30ms)라 효과가 작다. 미리보기 배포는 1인 사이드 프로젝트라 필요가 적다.
- 결론: 정적 파일은 이미 떠 있는 Caddy 가 내려주면 추가 비용·설정이 0 이다.

### 2-3. 왜 Caddy 인가 (nginx 대신)

- **HTTPS 자동**: 도메인만 적으면 Let's Encrypt 인증서 발급·갱신, 80→443 리디렉션을 알아서 한다. nginx 는 certbot 설치·갱신 cron·설정 리로드를 따로 챙겨야 한다.
- 설정이 짧다 (`deploy/caddy/` 두 파일 합쳐 약 40줄). WebSocket 프록시도 별도 설정 없이 된다.
- 프론트 빌드 결과를 Caddy 이미지 안에 넣어(`frontend/Dockerfile`) 프론트 전용 서버(nginx, `vite preview`)를 하나 덜 띄운다.

### 2-4. 채점: 호스트 Docker 소켓을 backend 에 연결

**결정**: backend 컨테이너에 `/var/run/docker.sock` 을 연결해 채점 컨테이너를 호스트 Docker 로 띄운다 (Docker-out-of-Docker).

- 채점 코드(`SandboxRunner`)를 그대로 쓴다. 로컬(Docker Desktop)과 운영이 같은 방식이다.
- Docker 안에 Docker 를 또 띄우는 방식(DinD)은 `--privileged` 가 필요해 더 위험하고 이미지 캐시도 따로 관리해야 한다.

**경로를 호스트와 똑같이 맞춰야 하는 이유**
- `SandboxRunner` 는 제출 코드·입력을 임시 폴더에 쓰고, 그 폴더를 채점 컨테이너의 `/judge/in` 에 **bind mount** 한다.
- bind mount 경로는 **호스트 Docker 가 호스트 파일시스템에서** 찾는다. backend 컨테이너 안의 `/tmp/judge-123` 은 호스트에 없다.
- 그래서 호스트 `/var/lib/coding-test/judge` 를 backend 컨테이너의 **같은 경로**에 연결하고, `-Djava.io.tmpdir=/var/lib/coding-test/judge` 로 임시 폴더를 그 아래에 만들게 했다.

**리눅스에서만 나는 권한 문제 (로컬 운영 구성 점검에서 발견, 수정함)**
- 증상: 운영 구성에서 정답 코드를 제출하면 Java·JavaScript 모두 `CE`. 컴파일 로그는 `file not found: Solution.java`.
- 원인: `Files.createTempDirectory` 는 리눅스에서 폴더를 `700`(만든 사람만 접근)으로 만든다. backend(root)가 만든 입력 폴더를 채점 컨테이너의 `sandbox` 유저(uid 1001)가 읽지 못해 `runner.sh` 의 복사가 실패했다. 윈도우·맥 Docker Desktop 은 bind mount 권한을 무시해서 로컬 개발·`judgeTest` 에서는 드러나지 않았다.
- 수정: `SandboxRunner` 가 입력 폴더를 `755` 로 바꾼다 (`allowSandboxUserToRead`). 수정 후 운영 구성에서 Java·JavaScript 모두 `AC 100` 확인.

**보안 (알고 감수하는 위험)**
- Docker 소켓을 가진 컨테이너는 호스트 root 와 같다. backend 에 원격 코드 실행 취약점이 생기면 서버 전체가 넘어간다.
- 감수한 이유: 1인 사이드 프로젝트, 서버에 다른 서비스·민감 데이터가 없음, backend 는 외부에 포트를 열지 않고 Caddy 뒤에 있음.
- 제출 코드 자체는 채점 컨테이너 안에서 네트워크 차단·읽기 전용·권한 제거·자원 제한으로 격리된다 (README 7장 "컨테이너 격리 옵션"). 소켓은 backend 만 가지고, 채점 컨테이너에는 없다.
- 강화 방법은 4장 "확장" 참고.

### 2-5. 왜 서버 한 대인가 (쿠버네티스·관리형 DB 없이)

- 오라클 Always Free 의 Ampere A1(4 OCPU / 24GB)은 한 대 기준 무료 한도다. 관리형 DB·로드밸런서는 유료이거나 무료 한도가 작다.
- 라운지 상태(접속자 위치, 책상, 관전 방)가 **서버 메모리**에 있다 (`LoungeRegistry`, Spring simple broker). 서버를 여러 대로 늘리려면 이 부분을 먼저 바꿔야 하므로, 지금은 한 대가 자연스럽다.
- 동시 채점 수(`judge.concurrency=4`)는 OCPU 4개에 맞춘 임시값이다. 배포 후 실제 측정으로 조정한다 (`docs/tuning.md`).

### 2-6. 문제 파이프라인은 배포에 포함하지 않는다

문제 수집·변형·검수(`pipeline/`)는 **개발자 PC 에서만** 돌리고, 결과는 Flyway SQL 파일로 레포에 들어간다.

- **LLM 비용**: `claude -p` 를 구독 로그인으로 실행한다. 서버에서 돌리면 API 키(종량제)가 필요하다.
- **저작권**: 원본 지문(`pipeline/workspace/`)이 서버나 공개 레포에 올라가지 않는다.
- **검수 기록**: 문제 추가가 SQL 파일 커밋이라 git 에 이력이 남고, 배포 때 Flyway 가 자동으로 넣는다. 운영 DB 에 직접 INSERT 하는 관리자 화면을 따로 만들 필요가 없다.
- **서버 부담**: 검증 단계에서 채점 컨테이너를 수백 번 띄운다. 운영 서버의 채점 용량을 쓰지 않는다.
- 자세한 설계: `pipeline/README.md`

## 3. 배포 절차

### 3-1. 서버 준비 (한 번만)

1. 오라클 콘솔 Security List 에 TCP 80, 443 인바운드 허용 (22 는 기본 허용)
2. 서버 방화벽(iptables) 에도 80, 443 허용. 오라클 Ubuntu 이미지는 기본으로 막혀 있다.
   규칙은 위에서부터 검사하므로 `REJECT` 줄보다 **앞에** 넣어야 한다. Ubuntu 24.04 이미지(2026-11)는 REJECT 가 5번이라 5번에 넣는다. 넣기 전에 번호를 확인한다
   ```bash
   sudo iptables -L INPUT -n --line-numbers
   sudo iptables -I INPUT 5 -m state --state NEW -p tcp --dport 80 -j ACCEPT
   sudo iptables -I INPUT 5 -m state --state NEW -p tcp --dport 443 -j ACCEPT
   sudo netfilter-persistent save
   ```
3. Docker 설치 (공식 apt 저장소), `sudo usermod -aG docker ubuntu`
4. 채점 임시 폴더: `sudo mkdir -p /var/lib/coding-test/judge`
5. 레포 clone 후 채점 이미지 빌드 (서버가 arm64 라 서버에서 직접 빌드)
   ```bash
   cd docker/judge
   docker build -f java.Dockerfile -t coding-test/judge-java .
   docker build -f javascript.Dockerfile -t coding-test/judge-javascript .
   ```

### 3-2. 도메인·OAuth

1. 도메인 DNS 에 A 레코드 `도메인 → 서버 공인 IP`
2. Google Cloud Console OAuth 클라이언트의 승인된 리디렉션 URI 에 `https://도메인/login/oauth2/code/google` 추가
3. 대화 기록에 노출된 적이 있는 Google client secret 은 배포 전에 재발급한다

### 3-3. 실행·업데이트

```bash
cp deploy/.env.example .env   # 값 채우기 (SITE_ADDRESS, PUBLIC_URL, 비밀번호, Google, JWT)
deploy/deploy.sh
docker compose -f compose.prod.yaml --env-file .env --env-file .deploy/state.env logs -f backend-blue   # 서비스 중인 색은 .deploy/state.env 의 ACTIVE_COLOR
```

`compose.prod.yaml` 을 `docker compose up` 으로 직접 띄우지 않는다. 어느 색이 어떤 이미지인지는 `deploy.sh` 가 `.deploy/state.env` 에 적어 넘기기 때문이다.

- 업데이트는 자동이다. master 에 push 되고 CI 테스트 3개(`backend-test`, `judge-test`, `production-smoke`)가 통과하면 `deploy` job 이 서버에 SSH 로 접속한다. 서버는 `git pull --ff-only` 후 `deploy/deploy.sh`(블루그린 배포, 3-6)를 돌리고, job 은 `https://pixelmogako.store/api/problems` 가 200 을 줄 때까지 최대 3분 기다린다. 새 Flyway 마이그레이션(새 문제 등)은 backend 시작 때 자동 적용된다.
- `--ff-only` 라서 서버에서 파일을 직접 고쳐 두면 배포가 실패한다. 서버와 git 이 어긋난 상태를 덮어쓰지 않고 드러내려는 것이다. 서버에서 고치지 말고 커밋으로 바꾼다.
- 배포 키는 서버 `~/.ssh/authorized_keys` 에서 배포 명령만 실행하게 묶여 있다. 키가 새어도 셸은 열리지 않는다.
  ```
  restrict,command="cd ~/coding-test && git pull --ff-only && deploy/deploy.sh" ssh-ed25519 AAAA... github-actions-deploy
  ```
  GitHub Secrets: `DEPLOY_SSH_KEY`(배포 키 개인키), `DEPLOY_HOST`(`ubuntu@서버 IP`), `DEPLOY_KNOWN_HOSTS`(서버 호스트 키, 가짜 서버 접속 방지). 서버 IP 가 바뀌면 `DEPLOY_HOST`·`DEPLOY_KNOWN_HOSTS` 를 다시 넣는다.
- `git pull` 을 스크립트 안이 아니라 `authorized_keys` 에서 먼저 하는 이유: bash 는 스크립트를 읽어 가며 실행하므로, 실행 중인 `deploy.sh` 를 pull 로 바꾸면 중간부터 엉뚱한 줄을 읽을 수 있다. pull 이 끝난 뒤 새 스크립트를 처음부터 실행하게 했다.
- 직접 배포해야 할 때는 서버에서 `cd ~/coding-test && git pull --ff-only && deploy/deploy.sh`.
- `.env` 는 git 제외 대상이다 (루트 `.gitignore`). backend 이미지에도 `backend/.env` 가 들어가지 않게 `backend/.dockerignore` 에서 뺐다.

### 3-4. 로컬에서 운영 구성 점검

같은 compose 를 다른 프로젝트 이름으로 띄워 확인한다. 로컬은 HTTP 라 `SITE_ADDRESS=:80`, `PUBLIC_URL=http://localhost`, `COOKIE_SECURE=false`.

```bash
COMPOSE_PROJECT_NAME=prodcheck ENV_FILE=<점검용 env> deploy/deploy.sh
```

- 프로젝트 이름을 꼭 따로 준다. 이 저장소 폴더 이름(`coding-test`)이 로컬 개발용 `compose.yaml` 의 프로젝트 이름과 같아서, 그대로 두면 개발용 MySQL 컨테이너를 같은 것으로 보고 건드린다.
- Windows Git Bash 에서는 `MSYS_NO_PATHCONV=1` 을 붙이고 `ENV_FILE` 을 Windows 경로로 준다. 붙이지 않으면 `caddy reload --config /etc/caddy/Caddyfile` 의 경로가 `C:/Program Files/Git/etc/...` 로 바뀐다.

띄운 뒤 `deploy/smoke-test.mjs` 로 제출 채점과 주요 경로를 확인한다. CI(`.github/workflows/ci.yml` 의 `production-smoke`)도 push 마다 같은 점검을 리눅스에서 한다. 채점 테스트(`judgeTest`)만으로는 2-4 의 권한 문제를 못 잡을 수 있어서다: CI 러너 유저의 uid 가 채점 컨테이너의 `sandbox` 와 같은 1001 이면 `700` 폴더도 "주인"으로 읽혀 버린다. 운영 구성에서는 backend 가 컨테이너 안 root 로 돌아 실제 서버와 같은 조건이 된다.

2026-11-17 점검 결과 (Docker Desktop, amd64):

| 항목 | 결과 |
|---|---|
| `/` , SPA 경로(`/problems/7`) | 200 (Caddy 정적 파일, 없는 경로는 index.html) |
| `/api/problems` | 200 (backend 로 프록시) |
| `/oauth2/authorization/google` | 302, `redirect_uri=http://localhost/login/oauth2/code/google` (`:8080` 없이 바깥 주소로 만들어짐 → forward-headers 설정 동작) |
| `/ws` WebSocket 핸드셰이크 | 같은 출처 101, 다른 출처(`Origin: http://evil.example`) 403 |
| 제출 채점 (문제 1, Java·JavaScript) | 둘 다 `AC 100` (권한 수정 후) |

### 3-5. 모니터링 (Prometheus + Grafana Cloud)

```
backend ── /actuator/prometheus ◀── 5초마다 가져감 ── [prometheus :9090] ── remote_write (걸러 낸 약 420개 시계열) ──▶ Grafana Cloud (대시보드·알림)
                                                                                                   ▲
https://pixelmogako.store/…  ◀── 바깥에서 사용자처럼 요청 (아래 확인 3개) ── Grafana Cloud Synthetic ─┘
```

- **backend**: Micrometer 가 지표를 만들고 Actuator 가 `/actuator/prometheus` 로 내놓는다. Caddy 가 `/actuator` 를 넘기지 않으므로 같은 compose 네트워크의 Prometheus 만 가져갈 수 있다.
- **prometheus**: 지표를 15일 보관한다 (`prometheus-data` 볼륨). 운영 설정은 `compose.prod.yaml` 의 `configs.prometheus-config` 에 있다(로컬은 `monitoring/prometheus/prometheus.yml`).
- **Grafana Cloud**: 대시보드와 알림은 여기 있다. 서버가 죽어도 그 직전까지의 지표가 남고, 서버가 죽은 것 자체를 알릴 수 있다. 무료 한도(활성 시계열 1만 개, 보존 14일)가 전송 빈도(DPM)까지 세므로, `write_relabel_configs` 로 대시보드가 쓰는 지표만 보낸다. HTTP 응답 시간 히스토그램은 시계열이 가장 많아서 제출·실행 접수(POST) 것만 보낸다.
- **대시보드**: `monitoring/grafana/dashboards/judge.json` 이 원본이다. 데이터 소스는 대시보드 위쪽의 "데이터 소스" 변수로 고르므로 로컬 Grafana 와 Cloud 에서 같은 파일을 쓴다. 패널마다 제목 옆 ⓘ 에 "무엇 / 정상 / 이상 신호 / 출처" 설명이 있다.
- **외부 노출 없음**: 9090 은 서버의 `127.0.0.1` 에만 연다. Grafana Cloud 로는 서버가 바깥으로 보내기만 하므로 Security List·iptables 에 열 필요가 없다.

**바깥 확인 (Synthetic Monitoring, 2026-12-03)**

"사용자가 못 쓰면 장애"라는 기준으로, 서버 안 지표(`up`)가 아니라 바깥에서 사용자처럼 요청해 본다(블랙박스 모니터링). 요청이 지나는 길이 다른 확인을 셋 두어 어디가 고장인지 가른다.

| 확인 (job) | 무엇을 | 주기 · 지역 | 월 실행 수 |
|---|---|---|---|
| `backend-api` | `GET /api/problems` 가 2xx | 5분 · 서울·도쿄 | 17,856 |
| `frontend-site` | `GET /` 가 2xx 이고 본문에 `/assets/index-`(빌드된 JS 링크)가 있음 | 5분 · 서울·도쿄 | 17,856 |
| `frontend-browser` | 실제 크롬으로 `/problems` 를 열어 1번 문제 링크(`a[href="/problems/1"]`)가 20초 안에 보임 (k6 browser 스크립트) | 10분 · 서울 | 4,464 |

- 무료 한도: API 확인 월 10만 회(지금 35,712), 브라우저 확인 월 1만 회(지금 4,464). 실행 수 = 주기당 1회 × 지역 수 (5분·2지역 = 한 달 31일 기준 17,856회).
- 확인 이름이 지표의 `job` 라벨이 된다. 이름을 바꾸면 그 이름을 쓰는 알림 식도 같이 고쳐야 한다(안 고치면 데이터 없음 → 알림이 조용히 안 울림).
- `frontend-browser` 는 화면을 실제로 여는 것이라 라운지에 잠깐 게스트 고양이가 들어왔다 나간다.

| `backend-api` | `frontend-site` | `frontend-browser` | 고장 난 곳 |
|---|---|---|---|
| 성공 | 성공 | 성공 | 정상 |
| 실패 | 실패 | 실패 | 입구: 서버 전체, DNS, 인증서, Caddy |
| 실패 | 성공 | 실패 | 백엔드 (502 면 컨테이너 죽음, 500 이면 DB 등 내부 오류) |
| 성공 | 실패 | 실패 | 프론트 파일 (배포 때 폴더가 비었거나 잘못 들어감) |
| 성공 | 성공 | 실패 | 프론트 JS 실행 오류(흰 화면) 또는 화면이 API 를 못 그림 |

**알림 (Grafana Cloud → Alerts & IRM, 폴더 `coding-test`)**

| 알림 | 조건 | 잡는 상황 |
|---|---|---|
| 사이트 확인 실패 (바깥 확인, 확인별) | `max by (job) (max_over_time(probe_success{job=~"backend-api\|frontend-site"}[11m])) or max by (job) (max_over_time(probe_success{job="frontend-browser"}[21m]))` < 1 | 확인(job)마다 따로 울리고 메일 제목에 job 이 나온다. HTTP 는 최근 11분(지역마다 2~3번) 동안 두 지역 모두 성공 0회, 브라우저는 최근 21분(2번) 성공 0회. 한 번 튀는 실패로는 울리지 않는다 |
| 채점이 5분 넘게 끝나지 않음 (**Cloud 등록 전**) | `max(judge_unfinished_oldest_age_seconds)` > 300, 데이터 없음은 정상으로 처리 | DB 장애나 배포 중에 멈춘 채점. 결과 조회는 200 으로 성공해 바깥 확인과 에러율에는 보이지 않는다. 로컬 Grafana 에는 `monitoring/grafana/provisioning/alerting/judge.yml` 로 들어 있다. Cloud 에는 이 지표를 내는 백엔드를 배포한 뒤 같은 조건으로 만든다 |

- 받는 곳은 contact point `coding-test-email` 이다. Cloud 는 조직 멤버의 주소로만 보낼 수 있다(다른 주소는 조직에 초대한 뒤 추가).
- 예전의 "백엔드 다운 또는 지표 끊김"(`up{job="backend"} < 1`)은 지웠다. 사용자 영향이 있는 경우는 바깥 확인이 다 잡고, 그것만 잡던 "Prometheus·Grafana Cloud 전송이 끊김"은 서비스 장애가 아니다. 또 블루그린(3-6)에서는 쉬는 색이 늘 `up=0` 이라 그대로 두면 계속 울린다.

**처음 한 번**

1. Grafana Cloud 의 Connections → Hosted Prometheus metrics → "From my local Prometheus server" 에서 토큰을 만들고, 나오는 주소·사용자 번호·토큰을 `.env` 의 `GRAFANA_CLOUD_PROMETHEUS_URL`, `GRAFANA_CLOUD_PROMETHEUS_USER`, `GRAFANA_CLOUD_PROMETHEUS_TOKEN` 에 넣는다 (`deploy/.env.example`).
2. `docker compose -f compose.prod.yaml --env-file .env up -d`
3. 대시보드는 Cloud 의 Dashboards → New → Import 에 `judge.json` 을 붙여 넣는다 (데이터 소스는 `grafanacloud-…-prom`).

**보기**

평소에는 Grafana Cloud(`https://<스택>.grafana.net`)의 "코딩 테스트 채점" 대시보드를 본다. Cloud 로 보내지 않은 지표나 5초 원본이 필요하면 내 PC 에서 터널을 열고 `http://localhost:9090` 에서 쿼리한다.

```bash
ssh -N -L 9090:127.0.0.1:9090 ubuntu@<서버 IP>
```

로컬 개발(`compose.yaml`)은 Prometheus·Grafana 를 둘 다 띄운다. `docker compose up -d` 후 백엔드를 `bootRun` 으로 띄우면 `http://localhost:3001` (admin / admin) 에서 같은 대시보드가 보인다.

### 3-6. 블루그린 배포 (무중단)

> 2026-12-03. 그 전에는 `compose up -d --build` 로 backend 컨테이너를 바꿔 끼워 배포마다 수십 초 502 가 났고, 프론트가 Caddy 이미지에 들어 있어 Caddy 까지 재시작됐다.

**구조**

```
Caddy (공식 이미지, 배포 때 재시작하지 않음)
 ├─ import /etc/caddy-active/active.caddy  ← "import /etc/caddy/site.caddy green" 한 줄 (.deploy/caddy/active.caddy)
 │    site.caddy: /api /ws /oauth2 → backend-{색}:8080, 그 밖 → /srv/frontend/{색}
 ├─ backend-blue  (coding-test/backend:<커밋>)   ┐ 서비스 중인 색만 켜져 있다.
 └─ backend-green (coding-test/backend:<커밋>)   ┘ 내려간 색도 컨테이너·이미지·프론트 폴더가 남아 롤백에 쓴다
```

- **백엔드**: 실행 중인 프로그램(WAS)이라 컨테이너 두 벌을 번갈아 띄운다.
- **프론트**: 빌드하면 정적 파일뿐이라 컨테이너가 필요 없다. 색마다 폴더(`.deploy/frontend/blue`, `green`)를 두고 Caddy 가 보는 폴더만 바꾼다. 프론트와 백엔드가 같은 `active.caddy` 한 줄로 **같은 reload 에서 함께** 바뀌어, 새 화면이 옛 API 를 부르는 틈이 없다.
- **Caddy**: 입구라 재시작하면 모두 끊긴다. 그래서 배포마다 바꾸는 것(프론트 파일, 가리키는 색)을 Caddy 이미지 밖으로 뺐다. Caddy 자체(버전 업그레이드)를 바꿀 때만 몇 초 끊긴다.
- 설정은 폴더째 연결한다(`deploy/caddy` → `/etc/caddy`, `.deploy/caddy` → `/etc/caddy-active`). 파일 하나만 연결하면, 파일을 새로 써서 바꿀 때(git pull, `mv`) 컨테이너는 옛 파일을 계속 본다.

**`deploy/deploy.sh` 순서** (blue 가 서비스 중일 때)

1. 채점 이미지, `coding-test/backend:<커밋>` 이미지를 빌드한다.
2. 프론트를 일회용 컨테이너로 빌드해 `.deploy/frontend/green` 에 넣는다. blue 가 만든 `assets` 파일도 복사해 둔다: 전환 전에 열어 둔 탭이 옛 JS 조각을 나중에 요청해도 404 가 나지 않게. 파일 이름에 내용 해시가 붙어 겹치지 않고, 한 세대 것만 옮겨서(`.own-assets`) 쌓이지 않는다.
3. `backend-green` 을 새 이미지로 띄우고 헬스 체크(`/actuator/health`, compose `healthcheck` + `up --wait`)가 통과할 때까지 최대 4분 기다린다. 새 Flyway 마이그레이션은 여기서 적용된다. **실패하면 green 을 내리고 멈춘다. blue 는 그대로 서비스 중**이다.
4. `active.caddy` 를 green 으로 바꾸고 `caddy reload`. 진행 중인 HTTP 요청은 끝까지 가고, 새 요청부터 green 으로 간다.
5. `backend-blue` 를 멈춘다. 종료 신호를 받은 backend 는 새 HTTP 요청을 받지 않고 진행 중인 요청을 끝낸 뒤 내려간다(`server.shutdown=graceful` 20초, compose `stop_grace_period` 30초). 채점은 기다리지 않는다.
6. 두 색이 쓰는 것 말고 남은 backend 이미지를 지운다.

상태는 `.deploy/state.env`(`ACTIVE_COLOR`, 색별 이미지)에 남는다. `.deploy/` 는 git 제외다.

**롤백**: 서버에서 `deploy/deploy.sh rollback`. 멈춰 있던 직전 색을 다시 켜고(이미지·프론트 폴더가 그대로 있다) 헬스 체크 → 전환 → 지금 색을 내린다. 직전 한 버전까지만 되돌릴 수 있다.

**두 버전이 함께 도는 동안 지켜야 할 것**

| 무엇 | 왜 | 어떻게 |
|---|---|---|
| 채점 | 서버가 켜질 때 DB 의 `PENDING`·`JUDGING` 을 전부 다시 채점한다(`JudgeRecovery`). 내릴 때는 채점이 끝나길 기다리지 않는다 | 새 서버가 이어받은 채점은 시도 번호가 올라가, 이전 서버가 늦게 끝내도 결과를 버린다. 이전 서버가 내려가며 멈춘 채점은 1분마다 확인해 5분이 지나면 다시 채점한다. **남은 것**: 이때 유저는 결과를 5~6분 기다린다. CI 의 "블루그린 무중단 점검"도 90초까지만 기다리므로, 내리는 순간 채점 중인 제출이 있으면 실패한다 (2026-12-21 두 번). 고치려면 내릴 때 진행 중인 채점이 끝나길 최대 20초쯤 기다린 뒤 DB 연결을 닫아야 한다 |
| DB 마이그레이션 | green 이 스키마를 바꾸는 동안 blue 는 옛 코드로 같은 DB 를 쓴다 | 칼럼 삭제·이름 변경은 한 번에 하지 않는다. "추가(이번 배포) → 옛 칼럼 안 쓰게 바꾸기 → 삭제(다음 배포)"로 나눈다. |
| 이미 열린 브라우저 탭 | 새로고침 전까지 옛 JS 로 새 backend 와 통신한다 | API·STOMP 메시지 형식을 바꿀 때는 한동안 두 형식을 함께 받거나 보낸다. 이 문제는 배포 방식과 상관없이 남는다 |
| 라운지 | 접속자·책상·최근 채팅이 서버 메모리에 있다 | reload 때 WebSocket 이 끊기고 클라이언트가 다시 연결해 green 에 `join` 한다(위치·책상은 클라이언트가 다시 보냄). 최근 채팅, 진행 중인 관전·페어는 사라진다. 없애려면 상태를 Redis 로 옮겨야 한다(4-2) |
| 자원 | 전환하는 동안 JVM 두 개, 채점 동시 수 4+4 | 겹치는 시간이 짧다(아래 측정). 그동안 채점이 조금 느려질 수 있다 |
| 모니터링 | Prometheus 가 두 색을 다 수집해 쉬는 색은 `up=0` | 장애 알림은 바깥 확인(3-5)으로만 해서 `up` 에 알림을 걸지 않는다. 대시보드에서 쉬는 색 그래프는 비어 보인다 |
| 로그인 도중 전환 | OAuth 로그인 요청 상태가 blue 의 세션에 있다 | 그 사이에 돌아오면 로그인이 한 번 실패한다. 다시 누르면 된다 |

**처음 한 번 (블루그린 이전 구성에서 넘어올 때)**

`.deploy/state.env` 가 없으면 처음으로 보고: blue 를 띄움 → 헬스 체크 → Caddy 를 새 구성(공식 이미지, 색 폴더)으로 다시 만들고 이전 구성의 `backend` 컨테이너를 지운다(`--remove-orphans`). **이때만 몇 초 끊긴다.**

**측정 (2026-12-03, 로컬 Docker Desktop, 같은 커밋으로 전환. 채점 중복 방지 코드가 있던 때라 채점 열은 지금과 다를 수 있다)**

요청을 계속 보내면서(GET `/api/problems`·`/`·`/problems/3` 50ms 간격 + 제출 채점을 끝나는 대로 다시 제출) 배포했다.

| 상황 | 걸린 시간 | GET 성공 / 실패 | 채점 (전부 AC 인가) |
|---|---|---|---|
| blue → green 배포 | 61초 | 1,536 / 0 | 53건, 실패 0, 가장 오래 걸린 것 3.3초 |
| green → blue 롤백 | 29초 | 786 / 0 | 29건, 실패 0 |
| 이전 구성 → blue (처음 한 번) | 76초 | 1,875 / 42 (약 5초 동안 502·연결 끊김) | 39건 전부 AC. 그 순간 채점 중이던 1건이 약 6분 뒤 완료 |

CI(`production-smoke`)도 같은 점검을 한다: 배포 스크립트로 띄운 뒤, 요청과 채점을 계속 보내면서 blue → green 배포와 green → blue 롤백을 하고 실패가 하나라도 있으면 실패한다.

### 3-7. AWS 구성 (Terraform, RDS)

`infra/` 는 같은 구성을 AWS 에 만든다: EC2 한 대(backend·Caddy·Prometheus)와 RDS MySQL 한 대. 오라클 서버와는 별개다.

- **DB 를 서버에서 분리한 이유**: `bootstrap.sh` 가 바뀌면 EC2 가 새로 만들어지고 디스크도 지워진다. DB 가 RDS 에 있으면 새 서버가 같은 DB 에 다시 연결한다.
- **연결**: Terraform 이 RDS 주소를 서버 `.env` 의 `DATABASE_HOST` 에 적는다. 이 값이 있으면 `deploy.sh` 가 mysql 컨테이너를 띄우지 않는다. 오라클 서버와 CI 는 값이 없어 컨테이너를 그대로 쓴다.
- **접근**: RDS 는 인터넷에 열지 않고 EC2 의 보안 그룹에서 오는 3306 만 받는다. 비밀번호는 Terraform 이 만들어 SSM 의 `DATABASE_PASSWORD` 에 넣고, Terraform 상태에는 남기지 않는다 (RDS MySQL 은 41자까지만 받아 `MYSQL_PASSWORD` 를 같이 쓰지 않는다).
- **백업**: 자동 백업 7일. 삭제 방지는 꺼 두었고, `terraform destroy` 때 최종 스냅샷 `coding-test-final` 을 남긴다. 같은 이름의 스냅샷이 있으면 다음 destroy 가 실패하므로 먼저 지운다.

**데이터를 잘못 지웠을 때**

```
infra/restore-database.sh                         # 되돌릴 수 있는 시간 범위를 보여 준다
infra/restore-database.sh "2026-12-21 15:29:59"   # 그 시각(한국 시간)으로 되돌린다
```

백업과 시점 복원은 RDS 기능을 쓰고, 스크립트는 AWS 가 해 주지 않는 나머지를 이어서 한다: backend 를 멈춤 → 그 시각의 새 DB 를 만듦 → 지금 DB 와 개수를 나란히 보여 주고 사람이 확인 → 새 DB 가 원래 이름(주소)을 이어받음 → backend 를 켜고 응답 확인 → Terraform 상태가 새 DB 를 가리키게 함.

- 되돌린 시각 뒤에 들어온 데이터는 사라진다. 그래서 자동으로 실행하지 않는다.
- 이름을 바꾸기 전에 실패하거나 그만두면 원래 DB 로 backend 를 다시 켠다.
- 옛 DB 는 `coding-test-old-<시각>` 으로 남는다. 확인이 끝나면 스크립트가 알려 주는 명령으로 지운다 (남겨 두면 요금이 나오고 `terraform destroy` 도 보안 그룹에서 막힌다).
- RDS 를 지우면 자동 백업도 함께 사라진다. 실제 유저를 받게 되면 삭제 방지(`deletion_protection`)를 켜고 다른 곳에 덤프도 둔다.

`infra/terraform.tfvars` 에 `ssh_allowed_cidr = "내 IP/32"` 를 적고 실행한다. 서버는 GitHub 의 `branch`(기본 master)를 받으므로 먼저 push 한다.

```
cd infra
terraform init
terraform apply
```

## 4. 나중에 확장하는 방법

부하가 생기는 순서대로 적었다. 측정 없이 미리 하지 않는다.

### 4-1. 채점이 밀릴 때 (가장 먼저 올 병목)

1. **동시 채점 수 조정**: `judge.concurrency`, 대기열 상한을 측정값으로 맞춘다 (`./gradlew concurrencyTest`, `docs/tuning.md`).
2. **채점 서버 분리**: 채점을 backend 밖의 작업자(worker)로 옮긴다. backend 는 제출을 메시지 큐(RabbitMQ, Redis Stream 등)에 넣고, 채점 전용 서버 여러 대가 꺼내 처리한다. 지금 구조(접수 → `PENDING` 저장 → 작업 스레드가 채점)가 이미 비동기라, 작업 스레드 부분을 큐 소비자로 바꾸면 된다 (README 2장 "비동기 채점 방식").
   - 이렇게 하면 Docker 소켓도 backend 에서 빠지고 채점 서버에만 남아 2-4 의 위험이 줄어든다.
3. **격리 강화**: 채점 서버에 gVisor(`runsc`) 런타임이나 rootless Docker 를 적용한다 (README 7장 "알려진 한계와 향후 강화").

### 4-2. 라운지 접속자가 많아질 때 (backend 여러 대)

- 라운지 상태가 서버 메모리에 있어서, backend 를 두 대로 늘리면 서로 다른 서버에 붙은 사람끼리 안 보인다.
- 바꿀 것: Spring simple broker → **외부 STOMP 브로커**(RabbitMQ STOMP 플러그인 relay), `LoungeRegistry`·`DeskRooms` → Redis 같은 공유 저장소.
- 로그인은 JWT 쿠키라 서버 상태가 없어 그대로 둬도 된다.
- Caddy 는 `reverse_proxy backend1:8080 backend2:8080` 처럼 여러 대로 나눌 수 있다.

### 4-3. 정적 파일·트래픽

- **Cloudflare 프록시**(무료)를 도메인 앞에 두면 정적 파일 CDN 캐시, DDoS 완화를 같은 출처 그대로 얻는다. Vercel 로 옮기는 것보다 바꿀 것이 적다 (WebSocket 도 지원).
- 프론트를 Vercel·Cloudflare Pages 로 옮기고 싶다면, CDN 단에서 `/api`, `/ws`, `/oauth2` 를 오라클로 넘기는 방식으로 **같은 출처를 유지**해야 2-2 의 문제가 생기지 않는다.

### 4-4. DB

- 우선 **백업**: `mysqldump` 를 cron 으로 매일 돌려 오라클 Object Storage(무료 20GB)에 올린다. (배포 직후 해야 할 일)
- 테스트 케이스 JSON 이 커지면 `test_cases` 를 별도 저장소(Object Storage)로 빼는 것을 검토한다 (README 8장 "JSON 컬럼 판단 기준").

### 4-5. 배포 자동화

- 지금은 GitHub Actions 가 서버에 SSH 로 접속해 서버에서 빌드한다 (3-3). 손으로 하던 절차를 그대로 옮긴 것이라 단순하고, 서버(4 OCPU/24GB)에 빌드 여유가 있다.
- 배포가 느려 불편해지면 Actions 의 arm64 러너(공개 레포 무료)에서 이미지를 빌드해 GHCR 에 올리고, 서버는 `docker pull` 만 하게 바꾼다. 서버에서 Gradle 빌드를 하지 않아 배포가 빨라진다. 이미지 태그로 롤백하는 것은 블루그린(3-6)에서 이미 한다.
