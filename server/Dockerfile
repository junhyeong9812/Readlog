# Readlog 서버 — 멀티스테이지(gradle 빌드 → JRE 21 실행).
# 런타임에 git/ssh CLI 포함: export 워커([GitCli])가 git 프로세스를 호출해 reading-log repo 에 push.
# BuildKit 비의존(legacy builder 호환) — heredoc·cache-mount 미사용, 레이어 캐시로 의존성 재사용.

# ── build stage ─────────────────────────────────────────────────────────────
FROM eclipse-temurin:21-jdk-jammy AS build
WORKDIR /workspace

# 1) 빌드 스크립트만 먼저 복사 → 의존성 레이어 캐시(소스만 바뀌면 deps 재다운로드 안 함).
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
RUN chmod +x gradlew
# gradle 배포판 + 의존성 워밍(레이어 캐시). 실패해도 본 빌드에서 재시도되므로 무시.
RUN ./gradlew --no-daemon dependencies > /dev/null 2>&1 || true

# 2) 소스 복사 후 bootJar. 테스트는 Testcontainers(도커)라 이미지 빌드에서 제외(-x test).
COPY src src
RUN ./gradlew --no-daemon clean bootJar -x test \
 && cp build/libs/*-SNAPSHOT.jar /workspace/app.jar

# ── runtime stage ───────────────────────────────────────────────────────────
FROM eclipse-temurin:21-jre-jammy AS runtime

# 마운트한 deploy key(호스트 소유 uid)와 컨테이너 app 유저 uid 를 맞추기 위한 빌드 인자.
# .9 호스트 유저의 id -u 가 1000 이 아니면: docker compose build --build-arg APP_UID=$(id -u) ...
ARG APP_UID=1000
ARG APP_GID=1000

# git/ssh: export push. curl: 헬스체크. ca-certificates: TLS.
RUN apt-get update \
 && apt-get install -y --no-install-recommends git openssh-client curl ca-certificates \
 && rm -rf /var/lib/apt/lists/*

RUN groupadd -g ${APP_GID} app \
 && useradd -u ${APP_UID} -g ${APP_GID} -m -d /home/app -s /usr/sbin/nologin app

# ssh 설정을 이미지에 굽는다(퍼미션 통제). deploy key·known_hosts 는 런타임에 read-only 마운트
# (/home/app/.readlog-secrets). [GitCli] 가 HOME 을 보존하므로 ssh 가 이 config 를 읽는다
# (GIT_SSH_COMMAND 는 GitCli env 화이트리스트에 없어 전달 불가 — 대신 이 config 로 동일 옵션 전달).
RUN mkdir -p /home/app/.ssh /home/app/.readlog-secrets /data/export \
 && printf '%s\n' \
      'Host github.com' \
      '    HostName github.com' \
      '    User git' \
      '    IdentityFile /home/app/.readlog-secrets/readlog_deploy_key' \
      '    IdentitiesOnly yes' \
      '    BatchMode yes' \
      '    StrictHostKeyChecking accept-new' \
      '    UserKnownHostsFile /home/app/.readlog-secrets/known_hosts' \
      > /home/app/.ssh/config \
 && chmod 700 /home/app/.ssh \
 && chmod 600 /home/app/.ssh/config \
 && chown -R app:app /home/app /data/export

COPY --from=build /workspace/app.jar /app/app.jar

# HOME → ssh config 위치. SERVER_ADDRESS=0.0.0.0 → 컨테이너 밖(포트매핑) 도달
# (application.yml 기본은 127.0.0.1 루프백이라 반드시 override). 컨테이너 메모리 상한 자동 반영.
ENV HOME=/home/app \
    SERVER_ADDRESS=0.0.0.0 \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0"

USER app
EXPOSE 12000
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
