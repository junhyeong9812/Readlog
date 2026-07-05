package xyz.junproject.readlog.data.db

/**
 * :app 조회용 프로젝션 (p04) — Room @Query 가 직접 매핑하는 뷰 전용 데이터.
 *
 * :data db 패키지에 두어 :app 의 [xyz.junproject.readlog.vm.ReadlogRepository] 포트가 그대로 재사용한다
 * (blind 테스트 FakeReadlogRepository·SyncDaoQueryTest 의 구현자 전제 P-query).
 */

/** 책 목록 행 — 책 메타 + 챕터 수·완성 챕터 수(one_line non-blank 인 챕터). */
data class BookProgress(
    val clientUuid: String,
    val title: String,
    val author: String?,
    val chapterCount: Int,
    val completedChapterCount: Int,
)

/** 목차 노드 — 트리 flatten 은 UI 몫. completed = 그 챕터 entry.oneLine non-blank. */
data class ChapterNode(
    val clientUuid: String,
    val parentClientUuid: String?,
    val position: Int,
    val title: String,
    val completed: Boolean,
)
