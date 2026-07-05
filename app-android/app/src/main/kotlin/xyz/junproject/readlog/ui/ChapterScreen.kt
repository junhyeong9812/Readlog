package xyz.junproject.readlog.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import xyz.junproject.readlog.domain.FragmentKind
import xyz.junproject.readlog.platform.AppContainer
import xyz.junproject.readlog.vm.ChapterVm

private val KIND_LABEL = mapOf(
    FragmentKind.THOUGHT to "생각",
    FragmentKind.FEELING to "느낌",
    FragmentKind.SENSE to "감각",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChapterScreen(
    container: AppContainer,
    chapterUuid: String,
    onBack: () -> Unit,
) {
    val vm: ChapterVm = viewModel(
        factory = viewModelFactory {
            initializer { ChapterVm(container.repository, chapterUuid, syncScheduler = container.syncScheduler) }
        },
    )
    val state by vm.state.collectAsStateWithLifecycle()
    var tab by remember { mutableIntStateOf(0) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("챕터") },
                navigationIcon = { TextButton(onClick = onBack) { Text("뒤로") } },
            )
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            TabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("조각") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("정리") })
            }
            when (tab) {
                0 -> FragmentsTab(vm, state)
                else -> EntryTab(vm, state)
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.FragmentsTab(
    vm: ChapterVm,
    state: ChapterVm.ChapterUiState,
) {
    // 목록(스크롤 영역) — 하단 입력바가 항상 보이도록 weight 로 남는 공간 차지.
    LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
        items(state.fragments, key = { it.clientUuid }) { f ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("[${KIND_LABEL[FragmentKind.valueOf(f.kind)]}] ${f.memo}")
                    f.location?.let { Text("위치 $it", style = MaterialTheme.typography.bodySmall) }
                }
                TextButton(onClick = { vm.onDeleteFragment(f.clientUuid) }) { Text("삭제") }
            }
            HorizontalDivider()
        }
    }

    // ── 하단 빠른 입력바(리서치 UX: 손 닿는 하단) — kind 3버튼 48dp + 메모 + 위치 + 저장 ──
    var kind by remember { mutableStateOf(FragmentKind.THOUGHT) }
    var memo by remember { mutableStateOf("") }
    var location by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().padding(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FragmentKind.entries.forEach { k ->
                FilterChip(
                    selected = kind == k,
                    onClick = { kind = k },
                    label = { Text(KIND_LABEL[k]!!) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
        OutlinedTextField(
            value = memo, onValueChange = { memo = it },
            label = { Text("메모") }, modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = location, onValueChange = { location = it },
                label = { Text("위치(선택)") }, modifier = Modifier.weight(1f),
            )
            Button(
                enabled = memo.isNotBlank(),
                onClick = {
                    vm.onAddFragment(kind, memo.trim(), location.ifBlank { null })
                    memo = ""; location = ""
                },
                modifier = Modifier.heightIn(min = 48.dp).size(width = 88.dp, height = 56.dp),
            ) { Text("저장") }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.EntryTab(
    vm: ChapterVm,
    state: ChapterVm.ChapterUiState,
) {
    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(16.dp)) {
        var summary by remember(state.loading) { mutableStateOf(state.summary.orEmpty()) }
        var refined by remember(state.loading) { mutableStateOf(state.refined.orEmpty()) }
        var oneLine by remember(state.loading) { mutableStateOf(state.oneLine.orEmpty()) }

        Text(if (state.completed) "완성됨 ✅" else "미완성", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = summary, onValueChange = { summary = it },
            label = { Text("요약") }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = refined, onValueChange = { refined = it },
            label = { Text("정리") }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = oneLine, onValueChange = { oneLine = it },
            label = { Text("한 줄(비우면 미완성)") }, modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    vm.onEntryDraftChange(summary.ifBlank { null }, refined.ifBlank { null }, oneLine.ifBlank { null })
                    vm.onSaveCompletion()
                },
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("완성 저장") }
            OutlinedButton(
                onClick = { vm.onCancelCompletion() },
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("완성 취소") }
        }

        if (state.rollupOneLines.isNotEmpty()) {
            HorizontalDivider(Modifier.padding(vertical = 12.dp))
            Text("하위 완성 한줄(롤업 재료)", style = MaterialTheme.typography.titleSmall)
            state.rollupOneLines.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium) }
        }
    }
}
