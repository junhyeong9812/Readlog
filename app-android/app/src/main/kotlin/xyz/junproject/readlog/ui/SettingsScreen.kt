package xyz.junproject.readlog.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.launch
import xyz.junproject.readlog.platform.AppContainer
import xyz.junproject.readlog.vm.SettingsVm
import xyz.junproject.readlog.vm.SyncMessage

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    container: AppContainer,
    onBack: () -> Unit,
) {
    val vm: SettingsVm = viewModel(
        factory = viewModelFactory {
            initializer { SettingsVm(container.repository, container.tokenStore, container.urlStore) }
        },
    )
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    LaunchedEffect(state.message) {
        state.message?.let { snackbar.showSnackbar(it); vm.onMessageShown() }
    }

    var confirmResync by remember { mutableStateOf(false) }
    if (confirmResync) {
        AlertDialog(
            onDismissRequest = { confirmResync = false },
            title = { Text("전체 재동기화") },
            text = { Text("로컬 데이터를 버리고 서버 전량을 다시 받습니다. 미전송 편집이 있으면 취소됩니다. 진행할까요?") },
            confirmButton = {
                TextButton(onClick = { confirmResync = false; vm.onFullResync() }) { Text("재동기화") }
            },
            dismissButton = { TextButton(onClick = { confirmResync = false }) { Text("취소") } },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("설정") },
                navigationIcon = { TextButton(onClick = onBack) { Text("뒤로") } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            var url by remember(state.serverUrl) { mutableStateOf(state.serverUrl) }
            var token by remember(state.token) { mutableStateOf(state.token) }

            Text("서버", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = url, onValueChange = { url = it },
                label = { Text("서버 주소 (https://...)") }, modifier = Modifier.fillMaxWidth(),
            )
            Button(onClick = { vm.onSaveUrl(url.trim()) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("주소 저장")
            }

            OutlinedTextField(
                value = token, onValueChange = { token = it },
                label = { Text("API 토큰") }, modifier = Modifier.fillMaxWidth(),
                visualTransformation = PasswordVisualTransformation(),
            )
            Button(onClick = { vm.onSaveToken(token.trim()) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("토큰 저장 (Keystore 암호화)")
            }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text("동기화", style = MaterialTheme.typography.titleMedium)
            Button(
                onClick = {
                    scope.launch {
                        val f = container.repository.flush()
                        val p = container.repository.pull()
                        snackbar.showSnackbar(SyncMessage.combined(f, p))
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("수동 동기화 (flush → pull)") }
            OutlinedButton(
                enabled = !state.resyncing,
                onClick = { confirmResync = true },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text(if (state.resyncing) "재동기화 중..." else "전체 재동기화") }
        }
    }
}
