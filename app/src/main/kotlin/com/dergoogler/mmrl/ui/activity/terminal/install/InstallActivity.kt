package com.dergoogler.mmrl.ui.activity.terminal.install

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.lifecycleScope
import com.dergoogler.mmrl.app.Event
import com.dergoogler.mmrl.review.ModuleInstallReview
import com.dergoogler.mmrl.review.ReviewSeverity
import com.dergoogler.mmrl.ui.activity.TerminalActivity
import com.dergoogler.mmrl.ui.activity.setBaseContent
import com.dergoogler.mmrl.viewmodel.BatchInstallBinding
import com.dergoogler.mmrl.viewmodel.InstallViewModel
import com.dergoogler.mmrl.viewmodel.PendingInstallReview
import dev.dergoogler.mmrl.compat.BuildCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch

class InstallActivity : TerminalActivity() {
    private val viewModel by viewModels<InstallViewModel>()
    private var pending by mutableStateOf<PendingInstallReview?>(null)
    private var preparing by mutableStateOf(false)
    private var executing by mutableStateOf(false)
    private var cancelling by mutableStateOf(false)
    private var result by mutableStateOf<String?>(null)
    private var index by mutableIntStateOf(0)
    private var uris: List<Uri> = emptyList()
    private var binding: BatchInstallBinding? = null
    private val attemptedModules = mutableSetOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uris = intent.data?.let { listOf(it) } ?: if (BuildCompat.atLeastT) {
            intent.getParcelableArrayListExtra("uris", Uri::class.java).orEmpty()
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra<Uri>("uris").orEmpty()
        }
        val batch = intent.getStringExtra("batch"); val item = intent.getStringExtra("item")
        if ((batch == null) != (item == null) || uris.size !in 1..32 || uris.distinct().size != uris.size || (batch != null && uris.size != 1)) {
            finish(); return
        }
        binding = if (batch != null && item != null) BatchInstallBinding(batch, item) else null
        // Do not replay a review or an installation following Activity/process recreation.
        if (savedInstanceState != null) { result = "Previous review interrupted. Inspect Activity and reopen the item for a fresh review."; index = uris.size }
        else prepare()
        setBaseContent {
            InstallScreen(viewModel, onRunningBack = { /* irreversible boundary; no pretend shell cancellation */ })
            if (preparing) AlertDialog(onDismissRequest = {}, title = { Text("Inspecting ZIP ${index + 1}/${uris.size}") },
                text = { Column { CircularProgressIndicator(); Text(if (cancelling) "Cancelling review…" else "Staging private bytes and validating archive structure. Nothing is installed.") } },
                confirmButton = { TextButton(enabled = !cancelling, onClick = { cancelling = true; terminalJob?.cancel() }) { Text("Cancel review") } })
            pending?.let { current -> ReviewDialog(current.review, index + 1, uris.size,
                onCancel = { reject(current) }, onApprove = { approval -> execute(current, approval) }) }
            if (!executing && !preparing && pending == null) result?.let { message ->
                AlertDialog(onDismissRequest = {}, title = { Text("Item result") }, text = { Text(message) },
                    confirmButton = { TextButton(onClick = {
                        result = null; if (++index < uris.size) prepare() else finish()
                    }) { Text(if (index + 1 < uris.size) "Review next item" else "Close") } },
                    dismissButton = { if (index + 1 < uris.size) TextButton(onClick = ::finish) { Text("Stop remaining items") } })
            }
        }
    }

    private fun prepare() {
        preparing = true; cancelling = false; viewModel.event = Event.LOADING
        terminalJob = lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val current = viewModel.prepareReview(uris[index], binding)
                if (current.review.metadata.id.lowercase(java.util.Locale.ROOT) in attemptedModules) {
                    viewModel.cancelReview(current); result = "Duplicate module identifier refused; no install started."
                } else pending = current
            } catch (e: CancellationException) { if (cancelling) result = "Review cancelled; no install started."; throw e }
            catch (_: Exception) { result = "ZIP review refused: invalid archive, metadata, blocked module, inaccessible or mismatched bytes. No install started." }
            finally { preparing = false; cancelling = false }
        }
    }
    private fun reject(current: PendingInstallReview) {
        if (pending !== current || preparing || executing) return
        pending = null; preparing = true; cancelling = true
        terminalJob = lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { viewModel.cancelReview(current); result = "Review declined. Download retained; no installation started." }
            catch (_: Exception) { result = "Review cancelled; journal needs inspection. No installation started." }
            finally { preparing = false; cancelling = false; viewModel.event = Event.FAILED }
        }
    }
    private fun execute(current: PendingInstallReview, approval: ModuleInstallReview.Approval) {
        if (pending !== current || executing || preparing) return
        pending = null; executing = true
        attemptedModules.add(current.review.metadata.id.lowercase(java.util.Locale.ROOT))
        terminalJob = lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val success = viewModel.installReviewed(current, approval)
                result = if (success) "Installer returned success. Review device state; no automatic acceptance or reboot." else "Installer did not complete successfully. Check Activity; no automatic retry."
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { result = "Installation or journal outcome requires reconciliation. No automatic retry." }
            finally { executing = false }
        }
    }
    override fun onDestroy() {
        val current = pending
        pending = null
        terminalJob?.cancel()
        if (current != null) {
            // ViewModel survives configuration changes; approval is discarded, not transferred to another Activity.
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + NonCancellable).launch {
                runCatching { viewModel.cancelReview(current) }
            }
        }
        super.onDestroy()
    }
    companion object {
        // The legacy flag is retained for binary/source callers but can never bypass the mandatory review.
        @Suppress("UNUSED_PARAMETER")
        fun start(context: Context, uri: List<Uri>, confirm: Boolean = true) {
            context.startActivity(Intent(context, InstallActivity::class.java).putParcelableArrayListExtra("uris", ArrayList(uri)))
        }
        fun start(context: Context, uri: Uri, confirm: Boolean = true) = start(context, listOf(uri), confirm)
        internal fun startBatch(context: Context, uri: Uri, batch: String, item: String) {
            context.startActivity(Intent(context, InstallActivity::class.java).putParcelableArrayListExtra("uris", arrayListOf(uri))
                .putExtra("batch", batch).putExtra("item", item))
        }
    }
}

@Composable
private fun ReviewDialog(review: ModuleInstallReview, index: Int, total: Int,
                         onCancel: () -> Unit, onApprove: (ModuleInstallReview.Approval) -> Unit) {
    var acknowledged by remember(review) { mutableStateOf(emptySet<String>()) }
    var error by remember(review) { mutableStateOf(false) }
    Dialog(onDismissRequest = onCancel) {
        Surface(shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp).heightIn(max = 600.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Installation review · $index/$total", style = MaterialTheme.typography.titleLarge)
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    item {
                        Text(review.metadata.name, style = MaterialTheme.typography.titleMedium)
                        Text("${review.metadata.id} · ${review.metadata.version} (${review.metadata.versionCode})")
                        Text("Author (unverified): ${review.metadata.author}")
                        Text(review.metadata.description)
                        Text("${review.identity.bytes} bytes · SHA-256\n${review.identity.digest.hex}")
                        Text("This approval expires after ten minutes and applies only to these exact bytes.")
                    }
                    items(review.findings, key = { it.code }) { finding ->
                        if (finding.severity == ReviewSeverity.ACKNOWLEDGEMENT) {
                            Row(verticalAlignment = Alignment.Top) {
                                Checkbox(checked = finding.code in acknowledged, onCheckedChange = { checked -> acknowledged = if (checked) acknowledged + finding.code else acknowledged - finding.code })
                                Column(Modifier.weight(1f)) {
                                    Text(finding.code.replace('_', ' '), color = MaterialTheme.colorScheme.error)
                                    Text(finding.detail)
                                }
                            }
                        } else Text(finding.detail)
                    }
                    items(review.scripts, key = { it.path }) { script ->
                        var show by remember { mutableStateOf(false) }
                        TextButton(onClick = { show = !show }) { Text(if (show) "Hide ${script.path}" else "Inspect ${script.path}") }
                        if (show) { Text(script.preview, style = MaterialTheme.typography.bodySmall); if (!script.complete) Text("Preview truncated; full script may contain additional behavior.") }
                    }
                }
                if (error) Text("Review expired or no longer valid. Cancel and reopen the item.", color = MaterialTheme.colorScheme.error)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onCancel) { Text("Decline") }
                    Button(enabled = !error && acknowledged == review.requiredAcknowledgements, onClick = {
                        val approval = runCatching { review.approve(acknowledged) }.getOrNull()
                        if (approval == null) error = true else onApprove(approval)
                    }) { Text("Approve & install") }
                }
            }
        }
    }
}
