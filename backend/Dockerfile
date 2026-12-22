# 운영용 백엔드 이미지. 빌드 컨텍스트는 backend/ (compose.prod.yaml).
# 서버(arm64)에서 직접 빌드하므로 멀티 아키텍처 빌드 설정이 필요 없다.

FROM eclipse-temurin:25-jdk AS build
WORKDIR /workspace
# 의존성 정의만 먼저 복사해 소스가 바뀌어도 의존성 다운로드 층은 캐시를 재사용한다
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
RUN ./gradlew --no-daemon dependencies > /dev/null
# RDS 가 진짜인지 확인할 AWS 루트 인증서(공개 파일)를 Java 가 읽는 형식으로 바꾼다. keytool 은 파일 하나에서 인증서 하나만 읽으므로 나눠 넣는다.
# 비밀번호는 형식상 필요할 뿐이고 비밀이 아니다
COPY certificates certificates
RUN csplit -sz -f rds- certificates/rds-ap-northeast-2.pem '/-----BEGIN CERTIFICATE-----/' '{*}' \
	&& for certificate in rds-*; do keytool -importcert -noprompt -storetype PKCS12 -storepass changeit -keystore rds-truststore.p12 -alias "$certificate" -file "$certificate"; done
COPY src src
RUN ./gradlew --no-daemon bootJar -x test && cp build/libs/*-SNAPSHOT.jar app.jar

FROM eclipse-temurin:25-jre
# compose 헬스 체크(/actuator/health)용. JRE 이미지에는 curl·wget 이 없다
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /workspace/app.jar /workspace/rds-truststore.p12 ./
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
