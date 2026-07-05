package xyz.junproject.readlog.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import xyz.junproject.readlog.data.db.FragmentEntity
import xyz.junproject.readlog.domain.EntryCompletion
import xyz.junproject.readlog.domain.FragmentKind
import xyz.junproject.readlog.vm.sync.NoopSyncScheduler
import xyz.junproject.readlog.vm.sync.SyncScheduler
import java.time.Instant
import java.util.UUID

/**
 * 챕터 화면 (spec §1) — 조각 목록/추가·soft delete + 정리 3필드·완성 저장/취소 + 롤업 재료.
 *
 * 완성 판정은 one_line non-blank([EntryCompletion]). completedAt 은 서버 set-once 미러:
 * 최초 완성 → now, 재완성/취소 → 원값 보존(resolveCompletedAt).
 */
class ChapterVm(
    private val repo: ReadlogRepository,
    private val chapterClientUuid: String,
    private val uuidGen: () -> String = { UUID.randomUUID().toString() },
    private val clock: () -> Instant = { Instant.now() },
    // T6: 쓰기 직후 즉시 동기화 예약 포트(마지막·기본값 — 기존 4-인자 호출/테스트 불변). 미배선 화면은 no-op.
    private val syncScheduler: SyncScheduler = NoopSyncScheduler,
) : ViewModel() {

    data class ChapterUiState(
        val loading: Boolean = true,
        val fragments: List<FragmentEntity> = emptyList(),
        val summary: String? = null,
        val refined: String? = null,
        val oneLine: String? = null,
        val completedAt: Instant? = null,
        val completed: Boolean = false,
        val rollupOneLines: List<String> = emptyList(),
    )

    private val _state = MutableStateFlow(ChapterUiState())
    val state: StateFlow<ChapterUiState> = _state.asStateFlow()

    // 영속(로드된) 정리의 식별자·set-once 판정 재료 — 초안 편집과 분리 보관.
    private var entryUuid: String? = null
    private var persistedOneLine: String? = null
    private var persistedCompletedAt: Instant? = null

    init {
        viewModelScope.launch { load() }
    }

    private suspend fun load() {
        val fragments = repo.fragmentsByChapter(chapterClientUuid)
        val entry = repo.entryByChapter(chapterClientUuid)
        entryUuid = entry?.clientUuid
        persistedOneLine = entry?.oneLine
        persistedCompletedAt = entry?.completedAt
        val rollup = repo.rollupOneLines(chapterClientUuid)
        _state.update {
            it.copy(
                loading = false,
                fragments = fragments,
                summary = entry?.summary,
                refined = entry?.refined,
                oneLine = entry?.oneLine,
                completedAt = entry?.completedAt,
                completed = !entry?.oneLine.isNullOrBlank(),
                rollupOneLines = rollup,
            )
        }
    }

    fun onAddFragment(kind: FragmentKind, memo: String, location: String? = null) {
        viewModelScope.launch {
            repo.stageFragmentWrite(uuidGen(), chapterClientUuid, location, kind, memo, deletedAt = null)
            syncScheduler.requestImmediate() // 실제 쓰기 직후 즉시 동기화 예약(디바운스).
            load()
        }
    }

    fun onDeleteFragment(clientUuid: String) {
        viewModelScope.launch {
            val f = _state.value.fragments.firstOrNull { it.clientUuid == clientUuid }
            if (f != null) {
                // 기존 필드 유지 + deletedAt 스탬프만 채워 재stage(soft delete).
                repo.stageFragmentWrite(
                    f.clientUuid, f.chapterClientUuid, f.location,
                    FragmentKind.valueOf(f.kind), f.memo, deletedAt = clock(),
                )
                syncScheduler.requestImmediate() // 대상 존재 → 실제 stage 발생 시에만 예약(no-op 삭제는 미예약).
            }
            load()
        }
    }

    fun onEntryDraftChange(summary: String?, refined: String?, oneLine: String?) {
        _state.update { it.copy(summary = summary, refined = refined, oneLine = oneLine) }
    }

    fun onSaveCompletion() {
        viewModelScope.launch {
            val s = _state.value
            // 저장 전 3필드 trim 정규화 — 서버 SQL TRIM 과 로컬 isBlank/EntryCompletion 판정을 같은 값으로 수렴시킨다
            // (예: "  한줄  " → "한줄", 공백뿐 → "" 로 blank 일치). completedAt 판정도 정규화된 oneLine 으로 수행.
            val oneLine = s.oneLine?.trim()
            val summary = s.summary?.trim()
            val refined = s.refined?.trim()
            val completedAt = EntryCompletion.resolveCompletedAt(
                previousOneLine = persistedOneLine,
                previousCompletedAt = persistedCompletedAt,
                newOneLine = oneLine,
                now = clock(),
            )
            // entryUuid 최초 생성은 read-then-set — ViewModel 콜백은 Main 에 confined 되어 동시 진입이 없음을 전제로
            // 단일 uuid 를 보장한다(멀티스레드 dispatcher 로 옮기면 이 결정 prefix 는 원자화가 필요).
            val uuid = entryUuid ?: uuidGen().also { entryUuid = it }
            repo.stageEntryWrite(uuid, chapterClientUuid, summary, refined, oneLine, completedAt)
            syncScheduler.requestImmediate() // 완성 저장 stage 직후 즉시 동기화 예약.
            load()
        }
    }

    fun onCancelCompletion() {
        viewModelScope.launch {
            val s = _state.value
            // one_line 비움(미완성) — completedAt 은 서버 set-once 미러라 원값 보존. summary·refined 는 저장 경로와
            // 동일하게 trim 정규화(SQL TRIM/isBlank 수렴).
            val summary = s.summary?.trim()
            val refined = s.refined?.trim()
            val completedAt = EntryCompletion.resolveCompletedAt(
                previousOneLine = persistedOneLine,
                previousCompletedAt = persistedCompletedAt,
                newOneLine = null,
                now = clock(),
            )
            // entryUuid 최초 생성의 Main-confinement 전제는 onSaveCompletion 주석 참조.
            val uuid = entryUuid ?: uuidGen().also { entryUuid = it }
            repo.stageEntryWrite(uuid, chapterClientUuid, summary, refined, null, completedAt)
            syncScheduler.requestImmediate() // 완성 취소도 stage 이므로 즉시 동기화 예약.
            load()
        }
    }
}
