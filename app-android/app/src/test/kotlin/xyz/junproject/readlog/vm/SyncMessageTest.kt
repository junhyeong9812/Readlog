package xyz.junproject.readlog.vm

import org.junit.Assert.assertTrue
import xyz.junproject.readlog.data.repo.FlushOutcome
import xyz.junproject.readlog.data.repo.PullOutcome
import xyz.junproject.readlog.domain.CursorRegressionException
import org.junit.Test

/**
 * 동기화 결과 → 사용자 메시지 매핑 순수 함수 blind 테스트 (spec §1 "FlushOutcome/PullOutcome별 메시지 분기").
 *
 * 메시지 문구는 구현 자유(로컬라이즈)라 **정확 문자열이 아니라 의미 키워드 포함**으로 계약한다(느슨한 결합).
 * MalformedResponse 는 "앱 업데이트 안내"를 반드시 포함해야 한다(spec §1 명시).
 *
 * ── 구현자 전제(§구현자 전제 P-메시지) ──
 *  object SyncMessage {
 *    fun forFlush(o: FlushOutcome): String
 *    fun forPull(o: PullOutcome): String
 *    fun combined(flush: FlushOutcome, pull: PullOutcome): String  // 우선순위: Malformed>오프라인>HttpError>Domain>성공
 *  }
 *  키워드 계약: 성공="완료", ServerUnreachable="오프라인"|"연결", HttpError(401)="인증"|"로그인",
 *    HttpError(기타)="서버"+상태코드, DomainFailure="오류"|"복구", MalformedResponse="업데이트".
 */
class SyncMessageTest {

    private fun assertContains(needle: String, actual: String) =
        assertTrue("메시지에 '$needle' 포함 기대: <$actual>", actual.contains(needle))

    @Test fun `flush 성공은 완료를 안내한다`() {
        assertContains("완료", SyncMessage.forFlush(FlushOutcome.Success(applied = 2, retained = 0)))
    }

    @Test fun `flush ServerUnreachable 은 오프라인을 안내한다`() {
        val m = SyncMessage.forFlush(FlushOutcome.ServerUnreachable)
        assertTrue(m.contains("오프라인") || m.contains("연결"))
    }

    @Test fun `flush HttpError 401 은 인증 재입력을 안내한다`() {
        val m = SyncMessage.forFlush(FlushOutcome.HttpError(401))
        assertTrue(m.contains("인증") || m.contains("로그인"))
    }

    @Test fun `flush HttpError 500 은 서버 오류와 상태코드를 안내한다`() {
        val m = SyncMessage.forFlush(FlushOutcome.HttpError(500))
        assertContains("서버", m)
        assertContains("500", m)
    }

    @Test fun `flush DomainFailure 는 복구 개입을 안내한다`() {
        val m = SyncMessage.forFlush(FlushOutcome.DomainFailure(CursorRegressionException(10, 5)))
        assertTrue(m.contains("오류") || m.contains("복구"))
    }

    @Test fun `flush MalformedResponse 는 앱 업데이트를 안내한다`() {
        assertContains("업데이트", SyncMessage.forFlush(FlushOutcome.MalformedResponse("미지 필드")))
    }

    @Test fun `pull MalformedResponse 는 앱 업데이트를 안내한다`() {
        assertContains("업데이트", SyncMessage.forPull(PullOutcome.MalformedResponse("미지 kind")))
    }

    @Test fun `pull 성공은 완료를 안내한다`() {
        assertContains("완료", SyncMessage.forPull(PullOutcome.Success(newCursor = 106, applied = 3, skipped = 0)))
    }

    // ── 결합 우선순위 ──

    @Test fun `flush 성공 pull Malformed 이면 결합 메시지는 업데이트 안내가 우선한다`() {
        val m = SyncMessage.combined(
            FlushOutcome.Success(1, 0),
            PullOutcome.MalformedResponse("미지 kind"),
        )
        assertContains("업데이트", m)
    }

    @Test fun `둘 다 성공이면 결합 메시지는 완료`() {
        val m = SyncMessage.combined(
            FlushOutcome.Success(1, 0),
            PullOutcome.Success(106, 2, 0),
        )
        assertContains("완료", m)
    }

    @Test fun `오프라인이 HttpError 보다 우선한다`() {
        val m = SyncMessage.combined(
            FlushOutcome.ServerUnreachable,
            PullOutcome.HttpError(500),
        )
        assertTrue(m.contains("오프라인") || m.contains("연결"))
    }
}
