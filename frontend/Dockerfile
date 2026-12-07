# 운영용 프론트 빌드 이미지. 빌드 컨텍스트는 frontend/.
# 프론트는 빌드하면 정적 파일뿐이라 이 이미지로 서비스하지 않는다. deploy/deploy.sh 가 빌드 결과(/workspace/dist)만 꺼내
# .deploy/frontend/<색> 폴더에 넣고, Caddy 가 그 폴더를 내려준다 (docs/deployment.md "블루그린 배포").

FROM node:22-alpine AS build
WORKDIR /workspace
RUN corepack enable && corepack prepare pnpm@10.34.9 --activate
COPY package.json pnpm-lock.yaml ./
RUN pnpm install --frozen-lockfile
COPY . .
RUN pnpm build
