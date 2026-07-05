package xyz.junproject.readlog

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric 스모크 (spec §2·C-17) — 실기기 없이 앱 조립을 검증한다.
 *
 * 1) android sqlite-bundled 런타임 드라이버 배선(p03 이월): AppContainer 가 Room 을 android 드라이버로
 *    열어 조회가 답한다(빈 DB → 빈 목록).
 * 2) MainActivity 기동: onCreate→setContent(NavHost 목록 화면)까지 크래시 없이 구성된다.
 *
 * 실기기 육안(설치·서버 연결·조각→완성→GitHub)은 USER-CHECKLIST.md 로 위임.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = ReadlogApplication::class, sdk = [34])
class SmokeTest {

    @Test fun `AppContainer 가 android Room 드라이버로 열려 조회가 답한다`() {
        val app = ApplicationProvider.getApplicationContext<ReadlogApplication>()
        val container = app.container
        assertNotNull(container.repository)
        val books = runBlocking { container.repository.booksWithProgress() }
        assertTrue("빈 DB 는 빈 목록", books.isEmpty())
    }

    @Test fun `MainActivity 가 목록 화면까지 크래시 없이 기동한다`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        assertNotNull("MainActivity 기동", controller.get())
    }
}
