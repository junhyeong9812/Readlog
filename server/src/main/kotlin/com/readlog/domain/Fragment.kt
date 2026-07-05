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

@Entity
@Table(name = "fragment")
class Fragment(

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    var id: Long? = null,

    @Column(name = "client_uuid", nullable = false, unique = true)
    var clientUuid: UUID,

    @Column(name = "chapter_id", nullable = false)
    var chapterId: Long,

    @Column(name = "location")
    var location: String? = null,

    @Column(name = "kind", nullable = false)
    var kind: String,

    @Column(name = "memo", nullable = false)
    var memo: String,

    @Column(name = "deleted_at")
    var deletedAt: OffsetDateTime? = null,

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
