package com.readlog.export

import com.readlog.sync.SyncDao
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * export_job outbox 기록 — design §6 트리거 판정 전수. 렌더·git·push 는 T3.
 *
 * 호출은 도메인 write 와 **같은 트랜잭션**(SyncUpsertService 항목 처리 중)에서 이뤄진다 →
 * job INSERT 실패나 항목 롤백이면 job 도 함께 사라진다(원자성).
 *
 * 메시지 계약(design §6):
 *  · BOOK 신규            → "[제목] 시작"
 *  · BOOK 제목 변경        → "[제목] 갱신"  (저자만 변경은 트리거 아님)
 *  · CHAPTER 변경          → "[제목] 목차 갱신"  (같은 책 PENDING 잡 있으면 디바운스 skip)
 *  · ENTRY 최초 완성 전이   → one_line 전문
 *  · 완성 Entry 영향 write → "[제목] 갱신"  (완성 entry 수정·완성 챕터 fragment 추가/수정/삭제·완성 취소)
 *  · 미완성만 건드는 write  → job 없음
 */
@Component
class ExportJobRecorder(private val dao: SyncDao) {

    /** BOOK write 후. */
    fun book(bookId: Long, isNew: Boolean, oldTitle: String?, newTitle: String) {
        when {
            isNew -> dao.insertExportJob(bookId, "[$newTitle] 시작")
            oldTitle != newTitle -> dao.insertExportJob(bookId, "[$newTitle] 갱신")
            else -> Unit   // 저자만 변경 등 — 트리거 아님
        }
    }

    /** CHAPTER write 후 — 목차 갱신(같은 책 PENDING 디바운스). */
    fun chapter(bookId: Long, bookTitle: String, bookClientUuid: UUID) {
        // R6: 디바운스 read(hasPendingExportJob) 전에 책 lock 을 잡아 동시 중복 PENDING 을 차단(TOCTOU).
        //   (CHAPTER upsert 가 이미 같은 키를 잡았으면 재진입 no-op — 자기방어적 획득)
        dao.advisoryLockBook(bookClientUuid)
        if (dao.hasPendingExportJob(bookId)) return   // 연속 목차 변경은 1개로 디바운스
        dao.insertExportJob(bookId, "[$bookTitle] 목차 갱신")
    }

    /**
     * FRAGMENT write 후 — old·new 챕터 중 하나라도 완성 entry 를 보유하면 갱신(R7).
     * 이동 시 원본 챕터의 산출물도 바뀌므로 old 챕터의 완성 여부도 판정한다(oldChapterId = 신규면 null).
     */
    fun fragment(bookId: Long, bookTitle: String, newChapterId: Long, oldChapterId: Long?) {
        val affects = dao.chapterHasCompletedEntry(newChapterId) ||
            (oldChapterId != null && oldChapterId != newChapterId && dao.chapterHasCompletedEntry(oldChapterId))
        if (affects) dao.insertExportJob(bookId, "[$bookTitle] 갱신")
    }

    /**
     * ENTRY write 후. 완성 판정은 **현재 one_line 존재**로 한다(R8 — set-once completed_at 아님).
     *  · firstCompletion(최초 완성 전이) → one_line 전문
     *  · 아니고 (직전 완성 || 현재 완성) → 갱신
     *        직전 완성(wasCompleted=old.oneLine!=null): 완성본 수정·완성 취소
     *        현재 완성(oneLine!=null): 취소 후 재완성(직전 미완성이지만 다시 완성)
     *  · 그 외(미완성→미완성: 취소 이후 미완성 수정 등) → job 없음
     */
    fun entry(
        bookId: Long,
        bookTitle: String,
        firstCompletion: Boolean,
        oneLine: String?,
        wasCompleted: Boolean,
    ) {
        when {
            firstCompletion -> dao.insertExportJob(bookId, oneLine!!)
            wasCompleted || oneLine != null -> dao.insertExportJob(bookId, "[$bookTitle] 갱신")
            else -> Unit
        }
    }
}
