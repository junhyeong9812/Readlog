package xyz.junproject.readlog.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 완성 판정과 completedAt (definition §2·§6 C-11 · design I3·§3 completed_at).
 *
 * - one_line 존재 = 완성(I3). 완성 전이 항목에 completedAt 포함, 미완성엔 미포함(null).
 * - 최초 완성 전이 시 completedAt = now(클라 시계). 이미 완성이면 기존 completedAt 유지(불변).
 * - one_line 이 blank/null 이면 완성 아님 → completedAt null.
 */
class EntryCompletionTest {

    @Test
    fun `미완성 최초 완성 전이는 completedAt 을 now 로 설정한다`() {
        val result = EntryCompletion.resolveCompletedAt(
            previousOneLine = null, previousCompletedAt = null,
            newOneLine = "한 문장 압축", now = Fx.t(5),
        )
        assertEquals(Fx.t(5), result)
    }

    @Test
    fun `이미 완성된 항목의 재편집은 기존 completedAt 을 유지한다`() {
        val result = EntryCompletion.resolveCompletedAt(
            previousOneLine = "기존 한줄", previousCompletedAt = Fx.t(2),
            newOneLine = "수정된 한줄", now = Fx.t(9),
        )
        assertEquals("완성일 불변", Fx.t(2), result)
    }

    @Test
    fun `one_line 이 없으면 미완성이라 completedAt 은 null 이다`() {
        val result = EntryCompletion.resolveCompletedAt(
            previousOneLine = null, previousCompletedAt = null,
            newOneLine = null, now = Fx.t(5),
        )
        assertNull(result)
    }

    @Test
    fun `one_line 이 공백뿐이면 완성이 아니다`() {
        val result = EntryCompletion.resolveCompletedAt(
            previousOneLine = null, previousCompletedAt = null,
            newOneLine = "   ", now = Fx.t(5),
        )
        assertNull("빈 문자열 완성 차단(I3)", result)
    }

    @Test
    fun `완성 항목의 payload 는 completedAt 을 담고 미완성 항목은 담지 않는다`() {
        val now = Fx.t(7)
        val completed = Fx.entry(
            chapter = "c-1", oneLine = "끝",
            completedAt = EntryCompletion.resolveCompletedAt(null, null, "끝", now),
        )
        val incomplete = Fx.entry(
            chapter = "c-1", summary = "정리만",
            completedAt = EntryCompletion.resolveCompletedAt(null, null, null, now),
        )
        assertEquals("완성 전이 항목 → completedAt 포함", now, completed.completedAt)
        assertNull("미완성 항목 → completedAt 미포함", incomplete.completedAt)
    }
}
