package xyz.junproject.readlog.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import xyz.junproject.readlog.data.db.BookProgress
import java.time.Instant
import java.time.ZoneId

/**
 * 책 목록 + 스트릭 + 수동 동기화 (spec §1). 스트릭은 완성 completedAt 을 로컬 계산([StreakCalculator]).
 * onSync: flush → pull 순차 → [SyncMessage.combined] → 목록·스트릭 재로딩.
 */
class BookListVm(
    private val repo: ReadlogRepository,
    private val clock: () -> Instant = { Instant.now() },
    private val zone: ZoneId = StreakCalculator.KST,
) : ViewModel() {

    data class BookListUiState(
        val loading: Boolean = true,
        val books: List<BookProgress> = emptyList(),
        val streak: Int = 0,
        val syncing: Boolean = false,
        val message: String? = null,
    )

    private val _state = MutableStateFlow(BookListUiState())
    val state: StateFlow<BookListUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch { load() }
    }

    private suspend fun load() {
        val books = repo.booksWithProgress()
        val completedAts = repo.completedEntryCompletedAts()
        val today = clock().atZone(zone).toLocalDate()
        val streak = StreakCalculator.currentStreak(completedAts, today, zone)
        _state.update { it.copy(loading = false, books = books, streak = streak) }
    }

    fun onSync() {
        if (_state.value.syncing) return // in-flight 중복 동기화 차단(R3) — 플래그는 launch 전 동기적으로 세운다.
        _state.update { it.copy(syncing = true, message = null) }
        viewModelScope.launch {
            try {
                val flush = repo.flush()
                val pull = repo.pull()
                val msg = SyncMessage.combined(flush, pull)
                load()
                _state.update { it.copy(message = msg) }
            } finally {
                _state.update { it.copy(syncing = false) } // 성공·예외 모두 플래그 해제.
            }
        }
    }

    /** 스낵바 소비 후 메시지 클리어. */
    fun onMessageShown() = _state.update { it.copy(message = null) }
}
