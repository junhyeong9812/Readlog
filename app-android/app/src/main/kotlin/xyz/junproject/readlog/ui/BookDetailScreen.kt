package xyz.junproject.readlog.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import xyz.junproject.readlog.data.db.ChapterNode
import xyz.junproject.readlog.platform.AppContainer
import xyz.junproject.readlog.vm.BookDetailVm

private data class FlatNode(val node: ChapterNode, val depth: Int)

/** 부모 우선·position 정렬로 트리를 flatten(들여쓰기용 depth 부여). */
private fun flatten(nodes: List<ChapterNode>): List<FlatNode> {
    val byParent = nodes.groupBy { it.parentClientUuid }
        .mapValues { e -> e.value.sortedBy { it.position } }
    val out = ArrayList<FlatNode>()
    fun walk(parent: String?, depth: Int) {
        byParent[parent]?.forEach { n ->
            out += FlatNode(n, depth)
            walk(n.clientUuid, depth + 1)
        }
    }
    walk(null, 0)
    return out
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookDetailScreen(
    container: AppContainer,
    bookUuid: String,
    onOpenChapter: (String) -> Unit,
    onBack: () -> Unit,
) {
    val vm: BookDetailVm = viewModel(
        factory = viewModelFactory {
            initializer { BookDetailVm(container.repository, bookUuid, syncScheduler = container.syncScheduler) }
        },
    )
    val state by vm.state.collectAsStateWithLifecycle()

    // null=닫힘, ""=루트 추가, uuid=그 챕터의 하위 추가.
    var addUnder by remember { mutableStateOf<String?>(null) }

    if (addUnder != null) {
        var title by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { addUnder = null },
            title = { Text(if (addUnder == "") "장 추가" else "하위 장 추가") },
            text = {
                OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("제목") })
            },
            confirmButton = {
                TextButton(
                    enabled = title.isNotBlank(),
                    onClick = {
                        vm.onAddChapter(title.trim(), parentClientUuid = addUnder?.ifEmpty { null })
                        addUnder = null
                    },
                ) { Text("추가") }
            },
            dismissButton = { TextButton(onClick = { addUnder = null }) { Text("취소") } },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("목차") },
                navigationIcon = { TextButton(onClick = onBack) { Text("뒤로") } },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { addUnder = "" }) { Text("+장", Modifier.padding(8.dp)) }
        },
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            when {
                state.loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                state.nodes.isEmpty() -> Text(
                    "장이 없습니다. 오른쪽 아래 +장 으로 추가하세요.",
                    Modifier.align(Alignment.Center).padding(24.dp),
                    textAlign = TextAlign.Center,
                )
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    items(flatten(state.nodes), key = { it.node.clientUuid }) { flat ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable { onOpenChapter(flat.node.clientUuid) }
                                .padding(start = (16 + flat.depth * 16).dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                (if (flat.node.completed) "✅ " else "▫️ ") + flat.node.title,
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier.padding(end = 8.dp),
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(onClick = { addUnder = flat.node.clientUuid }) { Text("하위+") }
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}
