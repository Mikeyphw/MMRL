package com.dergoogler.mmrl.ui.activity

import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import android.content.Context
import com.dergoogler.mmrl.database.activity.ActivityHistoryRepository
import com.dergoogler.mmrl.datastore.UserPreferencesRepository
import com.dergoogler.mmrl.download.DownloadEntry
import com.dergoogler.mmrl.download.DownloadState
import com.dergoogler.mmrl.service.DownloadService
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

class DownloadQueueActivity : MMRLComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setBaseContent { DownloadQueuePanel(onClose = ::finish) }
    }
}

@HiltViewModel
internal class DownloadQueueViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferences: UserPreferencesRepository,
    private val history: ActivityHistoryRepository,
) : ViewModel() {
    val entries = DownloadService.entries()
    val message = MutableStateFlow("")
    val busy = MutableStateFlow(false)
    init { perform { DownloadService.loadQueue(context) } }
    private fun perform(action: suspend () -> Unit) {
        if (busy.value) return
        busy.value = true
        viewModelScope.launch {
            try { action() }
            catch (_: Exception) { message.value = "Queue operation unavailable; no action inferred" }
            finally { busy.value = false }
        }
    }
    fun remove(row: DownloadEntry) = perform { DownloadService.removeEntry(context, row.id) }
    fun cancel(row: DownloadEntry) = perform { DownloadService.cancelEntry(context, row.id) }
    fun reconcile(row: DownloadEntry) = perform {
        message.value = if (DownloadService.reconcileEntry(context, row.id, preferences, history))
            "Exact published file verified; no download repeated" else "Publication remains uncertain. No file was deleted or republished."
    }
    fun retry(activity: Context, row: DownloadEntry, original: String) {
        try {
            DownloadService.retryLegacy(activity, row, original, object : DownloadService.IDownloadListener {
                override fun onSuccess(file: java.io.File) { message.value = "Verified download ready" }
                override fun onFailure(e: Throwable) { message.value = "Retry failed; check queue" }
            })
        } catch (_: Exception) { message.value = "Original HTTPS source identity differs" }
    }
}

@Composable
private fun DownloadQueuePanel(onClose: () -> Unit) {
    val vm: DownloadQueueViewModel = hiltViewModel()
    val entries by vm.entries.collectAsStateWithLifecycle(initialValue = emptyList())
    val message by vm.message.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var retry by remember { mutableStateOf<DownloadEntry?>(null) }
    var source by remember { mutableStateOf("") }
    BackHandler(onBack = onClose)
    Surface(modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Downloads", style = MaterialTheme.typography.headlineSmall)
                TextButton(onClick = onClose) { Text("Close") }
            }
            Text("Two active transfers. Interrupted downloads require an explicit retry. No automatic installation.")
            if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.primary)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(entries.asReversed(), key = { it.id }) { row ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Text(row.filename, style = MaterialTheme.typography.titleMedium)
                            Text("${row.state.name} · attempt ${row.attempt}/3 · ${row.bytes / 1024} KiB")
                            if (row.activity.isNotEmpty()) Text("Activity: ${row.activity}", style = MaterialTheme.typography.bodySmall)
                            when (row.state) {
                                DownloadState.QUEUED, DownloadState.RUNNING, DownloadState.RETRY_WAIT ->
                                    TextButton(enabled = !busy, onClick = { vm.cancel(row) }) { Text("Cancel") }
                                DownloadState.PUBLISHING -> Text("Verifying publication; cancellation may no longer be possible")
                                DownloadState.RECONCILIATION_REQUIRED -> {
                                    Text("Publication needs review; nothing is automatically replaced")
                                    TextButton(enabled = !busy, onClick = { vm.reconcile(row) }) { Text("Verify published file") }
                                }
                                else -> {
                                    if (row.state in setOf(DownloadState.INTERRUPTED, DownloadState.FAILED, DownloadState.CANCELLED)) {
                                        if (row.expectedDigest.isEmpty()) TextButton(enabled = !busy, onClick = { retry = row; source = "" }) { Text("Retry original source") }
                                        else Text("To retry a GitHub candidate, select the exact source again in GitHub sources. Metadata will be revalidated.")
                                    }
                                    if (row.state == DownloadState.INTERRUPTED) TextButton(enabled = !busy, onClick = { vm.cancel(row) }) { Text("Discard partial bytes") }
                                    TextButton(enabled = !busy, onClick = { vm.remove(row) }) { Text("Remove queue entry (not published file)") }
                                }
                            }
                        }
                    }
                }
                if (entries.isEmpty()) item { Text("No queued downloads") }
            }
        }
    }
    retry?.let { row ->
        AlertDialog(onDismissRequest = { retry = null; source = "" }, title = { Text("Retry original transfer") },
            text = { Column {
                Text("Enter the original HTTPS URL. It must match the saved source identity; no URL or token is saved in queue history.")
                OutlinedTextField(source, { source = it }, label = { Text("Original URL") }, visualTransformation = PasswordVisualTransformation())
            } }, confirmButton = { TextButton(enabled = source.startsWith("https://"), onClick = {
                vm.retry(context, row, source); retry = null; source = ""
            }) { Text("Retry") } }, dismissButton = { TextButton(onClick = { retry = null; source = "" }) { Text("Cancel") } })
    }
}
