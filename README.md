# Readlog

독서 글쓰기 훈련 시스템 — 책을 읽고 **뽑아내기 → 다듬기 → 한 문장 압축**의 3단계로 정리하는 개인 도구.
지하철에서는 조각(Fragment)을 빠르게 적고, 집에서는 정리(Entry)를 완성한다. 완성본은 자동으로 private 저장소에 마크다운으로 커밋된다 — 커밋 메시지가 곧 그날의 한 문장 압축이다.

## 구성

```
[Android 앱]  Kotlin·Compose·Room — 오프라인 우선, 수동/자동 동기화
     │ HTTPS (readlog.junproject.xyz — 오라클 nginx → 집 서버)
     ▼
[백엔드 server/]  Kotlin·Spring Boot 4.1·PostgreSQL 16
  · sync API: 멱등 batch upsert(클라 시계 LWW) + 단조 시퀀스 커서 pull
  · 조회 API: 목차 트리·롤업 재료·스트릭 통계
  · export 워커: 완성 Entry → 마크다운 렌더 → git commit·push (transactional outbox)
     ▼
[reading-log repo]  독후감 마크다운 (파생 저장소 — 사람은 읽기만)

[웹 뷰]  local-llm 웹의 "독서" 탭 — 읽기 전용 열람(별도 저장소)
```

## 핵심 설계 원칙

- **DB(PostgreSQL)가 유일한 진실원본** — git repo는 단방향 파생 산출물, 역동기화 없음.
- **완성 판정 = 한문장압축(one_line) 존재** — export·스트릭·롤업 자격이 전부 이 판정 하나를 따른다.
- **오프라인 우선** — 앱의 모든 쓰기는 Room에 먼저, outbox 큐가 서버로 밀어낸다(멱등 재전송 안전).
- **롤업은 재료 제시일 뿐** — 하위 챕터의 압축 문장들을 보여주되, 줄이는 훈련은 직접 한다.

## 저장소 구조

| 경로 | 내용 |
|------|------|
| `server/` | Spring Boot 백엔드 (Gradle, JDK 21 toolchain) |
| `app-android/` | Android 앱 — `:domain`(순수 JVM 동기화 로직) / `:data`(Room·Retrofit) / `:app`(Compose) |
| `docs/plans/` | 설계·페이즈별 spec/gate·리뷰 ledger·학습 산출물(OVERVIEW·changelog·learned·TECHNICAL) |
| `secrets/` | (VCS 제외) release keystore·deploy key |

## 빌드·테스트

```bash
# 백엔드 (Testcontainers — Docker 필요)
cd server && ./gradlew build

# 로컬 실행 (dev PostgreSQL)
docker compose -f compose.dev.yml up -d && ./gradlew bootRun   # 127.0.0.1:12000

# Android (SDK·JDK 21 toolchain 자동)
cd app-android && ./gradlew build            # :domain JVM 테스트 포함
./gradlew :app:assembleRelease               # 서명 APK (secrets/ keystore)
```

## 문서

전 과정의 설계 결정·리뷰 기록·학습 노트는 `docs/plans/` 아래에 작업(T1~)·페이즈 단위로 남긴다.
진입점: 각 작업 폴더의 `OVERVIEW.md` → 상세는 `changelog.md`(diff 의사결정)·`TECHNICAL.md`(동작 모델)·`learned.md`(학습 카탈로그).
