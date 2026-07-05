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
import java.util.UUID

/**
 * 스키마 정본은 Flyway V1 — 엔티티는 `ddl-auto: validate` 대조용 매핑만 (로직 없음).
 * 시각·sync_seq는 DB 소유(트리거/DEFAULT): insertable/updatable=false + @Generated 로 DB 생성값 재적재.
 * client_uuid·client_updated_at 는 앱 소유(payload 값).
 */
@Entity
@Table(name = "book")
class Book(

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    var id: Long? = null,

    @Column(name = "client_uuid", nullable = false, unique = true)
    var clientUuid: UUID,

    @Column(name = "title", nullable = false)
    var title: String,

    @Column(name = "author")
    var author: String? = null,

    @Column(name = "export_dir", unique = true)
    var exportDir: String? = null,

    @Column(name = "client_updated_at", nullable = false)
    var clientUpdatedAt: OffsetDateTime,

    @Generated(event = [EventType.INSERT, EventType.UPDATE])
    @Column(name = "sync_seq", nullable = false, insertable = false, updatable = false)
    var syncSeq: Long? = null,

    @Generated(event = [EventType.INSERT])
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    var createdAt: OffsetDateTime? = null,

    @Generated(event = [EventType.INSERT, EventType.UPDATE])
    @Column(name = "updated_at", nullable = false, insertable = false, updatable = false)
    var updatedAt: OffsetDateTime? = null,
)
