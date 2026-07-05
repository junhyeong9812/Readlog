package com.readlog.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.Generated
import org.hibernate.generator.EventType
import java.time.OffsetDateTime

/**
 * transactional outbox (서버→git). 동기화 테이블이 아니므로 sync_seq 트리거는 없다 —
 * 다만 updated_at touch 트리거(trg_export_job_update)는 있어 UPDATE 마다 서버 시계로 갱신된다.
 * created_at/updated_at 은 DB DEFAULT 소유(insertable/updatable=false).
 */
@Entity
@Table(name = "export_job")
class ExportJob(

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    var id: Long? = null,

    @Column(name = "book_id", nullable = false)
    var bookId: Long,

    @Column(name = "commit_message", nullable = false)
    var commitMessage: String,

    // 앱 소유 상태 — non-null 기본값. (nullable 이면 JPA가 NULL 을 명시 INSERT 해 DB DEFAULT 가 무효된다)
    @Column(name = "status", nullable = false)
    var status: String = "PENDING",

    @Column(name = "attempts", nullable = false)
    var attempts: Int = 0,

    @Column(name = "last_error")
    var lastError: String? = null,

    @Generated(event = [EventType.INSERT])
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    var createdAt: OffsetDateTime? = null,

    // updated_at 은 export_job 전용 BEFORE UPDATE 트리거가 갱신 — INSERT/UPDATE 모두 DB 생성값.
    @Generated(event = [EventType.INSERT, EventType.UPDATE])
    @Column(name = "updated_at", nullable = false, insertable = false, updatable = false)
    var updatedAt: OffsetDateTime? = null,
)
