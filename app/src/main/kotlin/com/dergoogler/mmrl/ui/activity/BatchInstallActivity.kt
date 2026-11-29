package com.dergoogler.mmrl.ui.activity

import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dergoogler.mmrl.review.*
import com.dergoogler.mmrl.viewmodel.BulkInstallViewModel

class BatchInstallActivity : MMRLComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setBaseContent { BatchPanel(intent.getStringExtra("batch"), ::finish) }
    }
}

@Composable
private fun BatchPanel(initial: String?, onClose: () -> Unit) {
    val vm: BulkInstallViewModel = hiltViewModel()
    val batches by vm.batches.collectAsStateWithLifecycle()
    val transfers by vm.downloadEntries.collectAsStateWithLifecycle(initialValue = emptyList())
    val message by vm.message.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val dispatching by vm.dispatching.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var selected by rememberSaveable { mutableStateOf(initial) }
    var retry by remember { mutableStateOf<BatchItem?>(null) }
    var acknowledge by remember { mutableStateOf<BatchItem?>(null) }
    var source by remember { mutableStateOf("") }
    LaunchedEffect(vm) { vm.observeBatches() }
    val batch = batches.singleOrNull { it.id == selected }
    BackHandler { if (selected != null) selected = null else onClose() }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Install batches", style = MaterialTheme.typography.headlineSmall)
                TextButton(onClick = { if (selected != null) selected = null else onClose() }) { Text(if (selected != null) "All batches" else "Close") }
            }
            if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.primary)
            Text("Transfers are retained individually. Every install requires a fresh review and its own explicit approval. An installer return is not device acceptance.")
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (batch == null) {
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(batches.asReversed(), key = { it.id }) { saved ->
                        Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
                            Text("${saved.items.size} modules · ${saved.returned} installer returns")
                            Text("Activity: ${saved.activity}", style = MaterialTheme.typography.bodySmall)
                            if (saved.needsReconciliation) Text("One or more results require reconciliation")
                            TextButton(onClick = { selected = saved.id }) { Text("Open batch") }
                        } }
                    }
                    if (batches.isEmpty()) item { Text("No saved batches. Add modules to the bulk selector to create one.") }
                }
            } else {
                val known = batch.items.sumOf { it.selection.estimate }
                Text("${batch.items.size} selected · ${batch.returned} installer returns · ${known / 1024} KiB estimated" +
                    if (batch.items.any { it.selection.estimate == 0L }) " (some sizes unknown)" else "")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !busy && !dispatching && batch.items.any { it.state == BatchItemState.PLANNED && BatchJournal.source(it.id) != null },
                        onClick = { vm.queuePlanned(context, batch) }) { Text("Download planned") }
                    if (dispatching) TextButton(onClick = vm::stopDispatching) { Text("Stop queuing") }
                }
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(batch.items, key = { it.id }) { row ->
                        val transfer = transfers.singleOrNull { it.id == row.transferId && it.source == row.selection.source && it.filename == row.selection.filename }
                        Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(row.selection.moduleId, style = MaterialTheme.typography.titleMedium)
                            Text(row.selection.filename)
                            Text(row.state.name.replace('_', ' '))
                            if (transfer != null && row.state == BatchItemState.DOWNLOADING) Text("${transfer.bytes / 1024} KiB · attempt ${transfer.attempt}/3 · ${transfer.state.name}")
                            if (row.digest.isNotEmpty()) Text("SHA-256: ${row.digest}", style = MaterialTheme.typography.bodySmall)
                            if (row.transferActivity.isNotEmpty()) Text("Download Activity: ${row.transferActivity}", style = MaterialTheme.typography.bodySmall)
                            if (row.installActivity.isNotEmpty()) Text("Install Activity: ${row.installActivity}", style = MaterialTheme.typography.bodySmall)
                            when (row.state) {
                                BatchItemState.PLANNED, BatchItemState.INTERRUPTED, BatchItemState.DOWNLOAD_FAILED, BatchItemState.CANCELLED -> {
                                    if (row.digest.isEmpty()) TextButton(enabled = !busy && !dispatching, onClick = {
                                        if (BatchJournal.source(row.id) != null) vm.download(context, batch, row, null)
                                        else { retry = row; source = "" }
                                    }) { Text(if (row.state == BatchItemState.PLANNED) "Download" else "Retry exact source") }
                                    if (row.state != BatchItemState.CANCELLED) TextButton(enabled = !busy, onClick = { vm.cancel(batch, row) }) { Text("Cancel item") }
                                }
                                BatchItemState.REQUESTING, BatchItemState.DOWNLOADING -> TextButton(enabled = !busy && transfer?.state?.name != "PUBLISHING", onClick = { vm.cancel(batch, row) }) { Text("Request cancellation") }
                                BatchItemState.DOWNLOADED, BatchItemState.REVIEW_FAILED -> {
                                    Button(enabled = !busy, onClick = { vm.review(context, batch, row) }) { Text("Review ZIP") }
                                    TextButton(enabled = !busy, onClick = { vm.cancel(batch, row) }) { Text("Skip item; keep download") }
                                }
                                BatchItemState.PUBLICATION_UNKNOWN -> Text("Check the download queue for publication reconciliation. No automatic retry.")
                                BatchItemState.INSTALLING -> Text("Privileged install in progress. No automatic retry or rollback.")
                                BatchItemState.INSTALL_UNKNOWN, BatchItemState.INSTALL_RETURNED -> {
                                    Text(if (row.acknowledged) "Outcome acknowledged; not independently accepted." else "Inspect Activity and device state. No automatic install retry or rollback.")
                                    if (!row.acknowledged) TextButton(enabled = !busy, onClick = { acknowledge = row }) { Text("Acknowledge outcome") }
                                }
                                BatchItemState.REVIEWING -> Text("Review in progress. Nothing is installed until confirmed.")
                            }
                        } }
                    }
                }
                if (batch.canClose) {
                    TextButton(enabled = !busy, onClick = { vm.discard(batch); selected = null }) { Text("Close batch; retain files and history") }
                }
            }
        }
    }
    val activeBatch = batch
    val ackItem = acknowledge
    if (activeBatch != null && ackItem != null) AlertDialog(onDismissRequest = { acknowledge = null },
        title = { Text("Record uncertain installer outcome") }, text = { Text("After inspecting Activity and device state, acknowledge that this operation will not be retried automatically. This does not establish installation success or rollback.") },
        confirmButton = { TextButton(onClick = { vm.acknowledge(activeBatch, ackItem); acknowledge = null }) { Text("Acknowledge") } },
        dismissButton = { TextButton(onClick = { acknowledge = null }) { Text("Cancel") } })
    val retryItem = retry
    if (activeBatch != null && retryItem != null) AlertDialog(onDismissRequest = { retry = null; source = "" },
        title = { Text("Original HTTPS source") }, text = { Column {
            Text("Only the exact original source identity is accepted. URLs and credentials are not stored in batch history.")
            OutlinedTextField(source, { source = it }, label = { Text("Original URL") }, visualTransformation = PasswordVisualTransformation())
        } }, confirmButton = { TextButton(enabled = source.startsWith("https://"), onClick = { vm.download(context, activeBatch, retryItem, source); retry = null; source = "" }) { Text("Queue") } },
        dismissButton = { TextButton(onClick = { retry = null; source = "" }) { Text("Cancel") } })
}
