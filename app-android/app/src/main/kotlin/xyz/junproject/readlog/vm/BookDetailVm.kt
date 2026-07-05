package xyz.junproject.readlog.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import xyz.junproject.readlog.data.db.ChapterNode
import xyz.junproject.readlog.vm.sync.NoopSyncScheduler
import xyz.junproject.readlog.vm.sync.SyncScheduler
import java.util.UUID

/**
 * 목차 트리 화면 (spec §1). 트리 로딩·완성 배지·챕터 추가(position 자동 = 같은 parent 형제 max+1).
 */
class BookDetailVm(
    private val repo: ReadlogRepository,
    private val bookClientUuid: String,
    private val uuidGen: () -> String = { UUID.randomUUID().toString() },
    // T6: 쓰기 직후 즉시 동기화 예약 포트(마지막·기본값 — 기존 3-인자 호출/테스트 불변). 미배선 화면은 no-op.
    private val syncScheduler: SyncScheduler = NoopSyncScheduler,
) : ViewModel() {

    data class BookDetailUiState(
        val loading: Boolean = true,
        val nodes: List<ChapterNode> = emptyList(),
    )

    private val _state = MutableStateFlow(BookDetailUiState())
    val state: StateFlow<BookDetailUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch { load() }
    }

    private suspend fun load() {
        val nodes = repo.chapterTree(bookClientUuid)
        _state.update { it.copy(loading = false, nodes = nodes) }
    }

    fun onAddChapter(title: String, parentClientUuid: String? = null) {
        viewModelScope.launch {
            val siblings = _state.value.nodes.filter { it.parentClientUuid == parentClientUuid }
            val position = (siblings.maxOfOrNull { it.position } ?: -1) + 1
            repo.stageChapterWrite(uuidGen(), bookClientUuid, parentClientUuid, position, title)
            syncScheduler.requestImmediate() // 챕터 stage 직후 즉시 동기화 예약(ChapterVm 과 동일 패턴).
            load()
        }
    }
}
