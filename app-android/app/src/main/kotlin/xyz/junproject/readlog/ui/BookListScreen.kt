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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import xyz.junproject.readlog.platform.AppContainer
import xyz.junproject.readlog.vm.BookListVm

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookListScreen(
    container: AppContainer,
    onOpenBook: (String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val vm: BookListVm = viewModel(
        factory = viewModelFactory { initializer { BookListVm(container.repository) } },
    )
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            vm.onMessageShown()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("독서 기록") },
                actions = {
                    TextButton(onClick = { vm.onSync() }, enabled = !state.syncing) {
                        Text(if (state.syncing) "동기화 중" else "동기화")
                    }
                    TextButton(onClick = onOpenSettings) { Text("설정") }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            Text(
                "🔥 연속 ${state.streak}일",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(16.dp),
            )
            HorizontalDivider()
            when {
                state.loading -> Box(Modifier.fillMaxSize()) { CircularProgressIndicator(Modifier.align(Alignment.Center)) }
                state.books.isEmpty() -> Box(Modifier.fillMaxSize()) {
                    Text("등록된 책이 없습니다. 동기화로 서버 데이터를 받아오세요.", Modifier.align(Alignment.Center).padding(24.dp))
                }
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    items(state.books, key = { it.clientUuid }) { b ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp)
                                .clickable { onOpenBook(b.clientUuid) }
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(b.title, style = MaterialTheme.typography.titleMedium)
                            Row {
                                b.author?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                                Text(
                                    "  완성 ${b.completedChapterCount}/${b.chapterCount}",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}
