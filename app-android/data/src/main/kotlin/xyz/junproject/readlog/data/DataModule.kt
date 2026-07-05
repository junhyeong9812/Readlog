package xyz.junproject.readlog.data

/**
 * :data 모듈 배선 확인용 placeholder (스캐폴드 p01).
 *
 * p03에서 여기에 들어올 것:
 *  - Room @Database(서버 미러 4엔티티 + outbox, outbox 항목에 단조 revision) — 엔티티 저장 + outbox 적재가 한 트랜잭션
 *  - DAO / Repository(로컬 우선 CRUD, pull 시 pending row skip)
 *  - Retrofit 서비스 + kotlinx.serialization DTO(서버 계약 fixture 소비 — server/src/test/resources/sync-fixtures)
 */
internal object DataModule
