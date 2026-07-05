package xyz.junproject.readlog.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import java.time.Instant

/**
 * Room 미러 4엔티티 + outbox + 단일행 커서 (definition §2 Room 불변식).
 *
 * · clientUuid 를 PK 로 쓴다(서버 계약과 동일 식별자 — 생성 시 1회 고정).
 * · ChapterEntity 는 BookEntity 로의 FK 를 선언해 고아 챕터를 차단한다(Room 기본 PRAGMA foreign_keys=ON).
 *   parentClientUuid 는 self-FK 를 두지 않는다(nullable 참조·pull 위상 순서는 도메인/DAO 가 보장).
 * · Fragment/Entry 는 chapter 로의 FK(+chapterClientUuid 인덱스)를 선언한다(R7 — 고아 조각/정리 차단).
 *
 * poison pull 안전 논증 (OQ1 종결 — R7):
 *   서버 pull 은 sync_seq 오름차순 전량 델타이고, 서버가 부여하는 seq 는 생성 인과를 따른다
 *   (book.seq < 그 책의 chapter.seq < 그 챕터의 fragment/entry.seq — 부모가 항상 먼저 생성돼 더 작은 seq).
 *   따라서 같은 pull 창에 자식이 오면 부모도 (같은 창 안이거나 이미 로컬에 적용돼) 반드시 존재하며,
 *   applyPull 은 books→chapters→fragments→entries 순으로 upsert 해 부모를 먼저 세운다.
 *   pending(로컬 미전송) 우선 skip 은 "로컬에 그 자식이 이미 존재"함을 뜻하므로 FK 부모도 로컬에 있다.
 *   → 서버가 부모 없는 자식 row 만 보내는 "poison" 은 정상 계약에서 발생 불가. 만약 발생하면 FK 위반이
 *     applyPull 트랜잭션을 통째로 롤백(커서 불변)해 조용한 고아 적재 대신 실패로 표면화한다(anti-silent-fallback).
 */
@Entity(tableName = "book")
data class BookEntity(
    @PrimaryKey val clientUuid: String,
    val title: String,
    val author: String?,
    val syncSeq: Long,
    val clientUpdatedAt: Instant,
)

@Entity(
    tableName = "chapter",
    foreignKeys = [
        ForeignKey(
            entity = BookEntity::class,
            parentColumns = ["clientUuid"],
            childColumns = ["bookClientUuid"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("bookClientUuid")],
)
data class ChapterEntity(
    @PrimaryKey val clientUuid: String,
    val bookClientUuid: String,
    val parentClientUuid: String?,
    val position: Int,
    val title: String,
    val syncSeq: Long,
    val clientUpdatedAt: Instant,
)

@Entity(
    tableName = "fragment",
    foreignKeys = [
        ForeignKey(
            entity = ChapterEntity::class,
            parentColumns = ["clientUuid"],
            childColumns = ["chapterClientUuid"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("chapterClientUuid")],
)
data class FragmentEntity(
    @PrimaryKey val clientUuid: String,
    val chapterClientUuid: String,
    val location: String?,
    val kind: String,
    val memo: String,
    val deletedAt: Instant?,
    val syncSeq: Long,
    val clientUpdatedAt: Instant,
)

@Entity(
    tableName = "entry",
    foreignKeys = [
        ForeignKey(
            entity = ChapterEntity::class,
            parentColumns = ["clientUuid"],
            childColumns = ["chapterClientUuid"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("chapterClientUuid")],
)
data class EntryEntity(
    @PrimaryKey val clientUuid: String,
    val chapterClientUuid: String,
    val summary: String?,
    val refined: String?,
    val oneLine: String?,
    val completedAt: Instant?,
    val syncSeq: Long,
    val clientUpdatedAt: Instant,
)

/** outbox — (clientUuid) 당 최신 스냅샷 1건 + 단조 revision(재편집마다 +1). payloadJson = SyncPayload 직렬화. */
@Entity(tableName = "outbox")
data class OutboxEntity(
    @PrimaryKey val clientUuid: String,
    val revision: Long,
    val payloadJson: String,
    val clientUpdatedAt: Instant,
)

/** 단일행(id=0) 증분 pull 커서 — maxSeq = 마지막으로 적용한 서버 syncSeq. */
@Entity(tableName = "sync_cursor")
data class SyncCursorEntity(
    @PrimaryKey val id: Int = 0,
    val maxSeq: Long,
)
