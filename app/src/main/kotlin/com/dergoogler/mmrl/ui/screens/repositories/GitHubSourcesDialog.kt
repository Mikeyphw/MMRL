package com.dergoogler.mmrl.ui.screens.repositories

import android.content.Context
import android.content.Intent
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
import com.dergoogler.mmrl.database.activity.ActivityHistoryRepository
import com.dergoogler.mmrl.github.*
import com.dergoogler.mmrl.service.DownloadService
import com.dergoogler.mmrl.ui.activity.DownloadQueueActivity
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.mikeyphw.mmrl.shared.OperationKind
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import javax.inject.Inject

@HiltViewModel
internal class GitHubSourcesViewModel @Inject constructor(
    @ApplicationContext private val context: Context, private val history: ActivityHistoryRepository,
) : ViewModel() {
    private fun store() = GitHubSourceStore(File(context.filesDir, "github-sources"))
    val rows = MutableStateFlow<List<GitHubSourceCache>>(emptyList())
    val busy = MutableStateFlow(false)
    val message = MutableStateFlow("")
    data class Choice(val settings: GitHubSourceSettings, val record: GitHubCandidateRecord, val entries: List<String>)
    val choice = MutableStateFlow<Choice?>(null)
    init { perform { rows.value = withContext(Dispatchers.IO) { store().read() } } }
    private fun perform(action: suspend () -> Unit) {
        if (busy.value) return
        busy.value = true
        viewModelScope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { message.value = "Operation unavailable. Cached entries do not authorize downloads." }
            finally { busy.value = false }
        }
    }
    fun save(slug: String, prereleases: Boolean, include: String, exclude: String, prefer: String,
             workflows: String, branches: String, token: String?) = perform {
        val id = history.beginOperation(OperationKind.UPDATE_CHECK)
        try {
            rows.value = withContext(Dispatchers.IO) {
                val client = GitHubCatalogClient(token); val binding = client.bind(slug)
                fun parts(s: String) = s.split(',').map(String::trim).filter(String::isNotEmpty)
                val settings = GitHubSourceSettings(binding.repository.fullName, binding.repositoryId, 0, prereleases,
                    parts(include), parts(exclude), parts(prefer), parts(workflows).map(String::toLong).toSet(), parts(branches).toSet())
                store().save(settings)
            }
            history.success(id); message.value = "Source saved. Refresh to discover verified candidates."
        } catch (e: Exception) { withContext(NonCancellable) { history.failed(id, "DOWNLOAD_FAILED") }; throw e }
    }
    fun remove(settings: GitHubSourceSettings) = perform { rows.value = withContext(Dispatchers.IO) { store().remove(settings.repositoryId) } }
    fun refresh(settings: GitHubSourceSettings, token: String?) = perform {
        val id = history.beginOperation(OperationKind.UPDATE_CHECK)
        try {
            rows.value = withContext(Dispatchers.IO) { store().refresh(GitHubCatalogClient(token).refresh(settings)) }
            history.success(id); message.value = "Catalog refreshed; each download is revalidated separately."
        } catch (e: Exception) { withContext(NonCancellable) { history.failed(id, "DOWNLOAD_FAILED") }; throw e }
    }
    fun download(activity: Context, settings: GitHubSourceSettings, record: GitHubCandidateRecord, token: String?, nested: String? = null) = perform {
        val candidate = withContext(Dispatchers.IO) {
            require(store().read().any { it.settings == settings }); GitHubCatalogClient(token).revalidate(settings, record)
        }
        val filename = if (record.kind == "release") record.name else "github-artifact-${record.assetId}-${nested?.hashCode()?.toUInt()?.toString(16) ?: "module"}.zip"
        choice.value = null
        DownloadService.startCandidate(activity, DownloadService.TaskItem(candidate.stableIdentity.hashCode(), candidate.downloadUrl, filename, record.name, settings.slug),
            object : DownloadService.IDownloadListener {
                override fun onSuccess(file: File) { message.value = "Verified ZIP ready in Downloads. No installation started." }
                override fun onFailure(e: Throwable) { message.value = "Download not completed; inspect queue." }
                override fun onArchiveChoices(choices: List<String>) { choice.value = Choice(settings, record, choices); message.value = "Select an exact module inside the artifact." }
            }, DownloadService.SourceAuthorization(candidate, settings, record, token, nested))
        message.value = "Download requested; check queue for progress."
    }
}

@Composable
internal fun GitHubSourcesDialog(onClose: () -> Unit) {
    val vm: GitHubSourcesViewModel = hiltViewModel()
    val rows by vm.rows.collectAsStateWithLifecycle(); val busy by vm.busy.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle(); val choice by vm.choice.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var slug by remember { mutableStateOf("") }; var include by remember { mutableStateOf("") }
    var exclude by remember { mutableStateOf("") }; var prefer by remember { mutableStateOf("") }
    var workflows by remember { mutableStateOf("") }; var branches by remember { mutableStateOf("") }
    var prereleases by remember { mutableStateOf(false) }; var token by remember { mutableStateOf("") }
    var confirmRemove by remember { mutableStateOf<GitHubSourceSettings?>(null) }
    AlertDialog(onDismissRequest = onClose, title = { Text("GitHub module sources") }, text = {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Text("ZIP downloads only. Tokens stay in memory. Checksums verify bytes, not publisher trust. Cached entries require online revalidation.")
                OutlinedTextField(slug, { slug = it }, label = { Text("owner/repository") }, singleLine = true)
                OutlinedTextField(include, { include = it }, label = { Text("Include names (comma-separated)") })
                OutlinedTextField(exclude, { exclude = it }, label = { Text("Exclude names") })
                OutlinedTextField(prefer, { prefer = it }, label = { Text("Preferred names") })
                Row { Checkbox(prereleases, { prereleases = it }); Text("Include prereleases") }
                OutlinedTextField(workflows, { workflows = it }, label = { Text("Actions workflow IDs (optional)") })
                OutlinedTextField(branches, { branches = it }, label = { Text("Allowed branches (optional)") })
                OutlinedTextField(token, { token = it }, label = { Text("GitHub token (optional)") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
                TextButton(enabled = !busy && slug.isNotBlank(), onClick = { vm.save(slug, prereleases, include, exclude, prefer, workflows, branches, token.ifBlank { null }) }) { Text("Save source") }
                TextButton(onClick = { context.startActivity(Intent(context, DownloadQueueActivity::class.java)) }) { Text("Download queue") }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message.isNotEmpty()) Text(message)
            }
            items(rows, key = { it.settings.repositoryId }) { row ->
                Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(8.dp)) {
                    Text(row.settings.slug, style = MaterialTheme.typography.titleMedium)
                    Text(if (row.fetchedAt == 0L) "Not refreshed" else "Cached metadata · ${row.records.size} candidates · revalidation required")
                    Row { TextButton(enabled = !busy, onClick = { vm.refresh(row.settings, token.ifBlank { null }) }) { Text("Refresh") }
                        TextButton(enabled = !busy, onClick = { val s = row.settings; slug = s.slug; prereleases = s.prereleases; include = s.include.joinToString(","); exclude = s.exclude.joinToString(","); prefer = s.prefer.joinToString(","); workflows = s.workflows.joinToString(","); branches = s.branches.joinToString(",") }) { Text("Edit") }
                        TextButton(enabled = !busy, onClick = { confirmRemove = row.settings }) { Text("Remove") } }
                    for (record in row.records) {
                        Text(record.name, style = MaterialTheme.typography.bodyLarge)
                        Text(if (record.kind == "release") "Release ${record.tag}" else "Actions ${record.runId} · attempt ${record.attempt} · ${record.commit.take(12)}")
                        Text("${record.size / 1024} KiB · SHA-256 ${record.digest.take(12)}…")
                        TextButton(enabled = !busy, onClick = { vm.download(context, row.settings, record, token.ifBlank { null }) }) { Text("Verify and download") }
                    }
                } }
            }
        }
    }, confirmButton = { TextButton(onClick = onClose) { Text("Close") } })
    choice?.let { selected -> AlertDialog(onDismissRequest = { vm.choice.value = null }, title = { Text("Choose module ZIP") }, text = {
        LazyColumn(Modifier.heightIn(max = 400.dp)) { items(selected.entries) { entry ->
            TextButton(enabled = !busy, onClick = { vm.download(context, selected.settings, selected.record, token.ifBlank { null }, entry) }) { Text(entry) }
        } }
    }, confirmButton = { TextButton(onClick = { vm.choice.value = null }) { Text("Cancel") } }) }
    confirmRemove?.let { selected -> AlertDialog(onDismissRequest = { confirmRemove = null }, title = { Text("Remove ${selected.slug}?") },
        text = { Text("Removes only the saved catalog, not downloaded files.") }, confirmButton = { TextButton(onClick = { vm.remove(selected); confirmRemove = null }) { Text("Remove") } },
        dismissButton = { TextButton(onClick = { confirmRemove = null }) { Text("Cancel") } }) }
}
