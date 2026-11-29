package com.dergoogler.mmrl.viewmodel

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.dergoogler.mmrl.R
import com.dergoogler.mmrl.datastore.UserPreferencesRepository
import com.dergoogler.mmrl.model.local.BulkModule
import com.dergoogler.mmrl.model.online.VersionItem
import com.dergoogler.mmrl.repository.LocalRepository
import com.dergoogler.mmrl.repository.ModulesRepository
import com.dergoogler.mmrl.service.DownloadService
import com.dergoogler.mmrl.utils.Utils
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.dergoogler.mmrl.app.Const
import com.dergoogler.mmrl.download.DurableDownloadQueue
import com.dergoogler.mmrl.download.DownloadEntry
import com.dergoogler.mmrl.download.ModuleDownloadPublisher
import com.dergoogler.mmrl.download.ModuleZipTransfer
import com.dergoogler.mmrl.review.*
import com.dergoogler.mmrl.database.activity.ActivityHistoryRepository
import com.dergoogler.mmrl.ui.activity.BatchInstallActivity
import com.dergoogler.mmrl.ui.activity.terminal.install.InstallActivity
import io.github.mikeyphw.mmrl.shared.OperationKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import java.io.File
import javax.inject.Inject

@HiltViewModel
class BulkInstallViewModel
    @Inject
    constructor(
        application: Application,
        localRepository: LocalRepository,
        modulesRepository: ModulesRepository,
        userPreferencesRepository: UserPreferencesRepository,
        private val history: ActivityHistoryRepository,
    ) : MMRLViewModel(application, localRepository, modulesRepository, userPreferencesRepository) {
        private val bulkModulesFlow = MutableStateFlow(listOf<BulkModule>())
        val bulkModules get() = bulkModulesFlow.asStateFlow()

        fun addBulkModule(
            module: BulkModule,
            onSuccess: () -> Unit,
            onFailure: (error: String) -> Unit,
        ) {
            val currentModules = bulkModulesFlow.value
            if (currentModules.any { it.id.equals(module.id, true) }) {
                onFailure(context.getString(R.string.bulk_install_module_already_added))
            } else {
                bulkModulesFlow.value = currentModules + module
                onSuccess()
            }
        }

        fun removeBulkModule(module: BulkModule) {
            bulkModulesFlow.value -= module
        }

        fun clearBulkModules() {
            bulkModulesFlow.value = listOf()
        }

        internal val batches = BatchJournal.batches
        internal val downloadEntries = DownloadService.entries()
        internal val message = MutableStateFlow("")
        internal val busy = MutableStateFlow(false)

        internal fun createBatch(activity: Context, items: List<BulkModule>, onSuccess: () -> Unit, onFailure: () -> Unit) {
            perform(onFailure) {
                val selections = items.map { item ->
                    val version = item.versionItem
                    val uri = java.net.URI(version.zipUrl)
                    require(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null && uri.rawFragment == null && uri.port in setOf(-1, 443))
                    BatchSelection(item.id, Utils.getFilename(item.name, version.version, version.versionCode, "zip"),
                        DurableDownloadQueue.identity(version.zipUrl), (version.size?.toLong() ?: 0L).coerceIn(0, DownloadEntry.LIMIT))
                }
                // Check the immutable selection before recording an operation.
                InstallBatch(java.util.UUID.randomUUID().toString(), "activity:" + java.util.UUID.randomUUID(),
                    selections.map { BatchItem(java.util.UUID.randomUUID().toString(), it) })
                val existing = withContext(Dispatchers.IO) { BatchJournal.use(context) { it.findSelection(selections) } }
                if (existing != null) {
                    existing.items.forEach { row -> items.singleOrNull { it.id == row.selection.moduleId }?.let { BatchJournal.remember(row.id, it.versionItem.zipUrl) } }
                    activity.startActivity(Intent(activity, BatchInstallActivity::class.java).putExtra("batch", existing.id)); onSuccess(); return@perform
                }
                val parent = history.beginOperation(OperationKind.BATCH)
                val batch = try { withContext(Dispatchers.IO) {
                    BatchJournal.use(context) { it.create(parent, selections) }.also { saved ->
                        saved.items.zip(items).forEach { (row, item) -> BatchJournal.remember(row.id, item.versionItem.zipUrl) }
                    }
                } } catch (e: Exception) { history.failed(parent, "OPERATION_FAILED"); throw e }
                activity.startActivity(Intent(activity, BatchInstallActivity::class.java).putExtra("batch", batch.id))
                onSuccess()
            }
        }

        private fun perform(onFailure: () -> Unit = {}, action: suspend () -> Unit) = viewModelScope.launch {
            if (busy.value) return@launch
            busy.value = true
            try { action() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { message.value = "Batch operation refused or unavailable; no success inferred"; onFailure() }
            finally { busy.value = false }
        }

        internal fun observeBatches() = viewModelScope.launch {
            try {
                DownloadService.loadQueue(context)
                withContext(Dispatchers.IO) { BatchJournal.use(context) { it.snapshot() } }
                DownloadService.entries().collect {
                    withContext(Dispatchers.IO) { BatchJournal.sync(context) { DownloadService.currentEntries(context) } }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { message.value = "Batch journal unavailable. No action was retried." }
        }

        internal fun download(activity: Context, batch: InstallBatch, row: BatchItem, supplied: String?) = perform { launchOne(activity, batch, row, supplied) }

        private suspend fun launchOne(activity: Context, batch: InstallBatch, row: BatchItem, supplied: String?) {
            val url = supplied ?: BatchJournal.source(row.id) ?: error("Original source required")
            val uri = java.net.URI(url)
            require(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null && uri.rawFragment == null && uri.port in setOf(-1,443))
            val requested = withContext(Dispatchers.IO) { BatchJournal.use(context) { it.request(batch.id, row.id, url) } }
            BatchJournal.remember(row.id, url)
            val task = DownloadService.TaskItem(row.id.hashCode(), url, row.selection.filename, row.selection.moduleId, null)
            // The durable request binding is written before foreground dispatch. Callbacks are not success authority.
            val listener = object : DownloadService.IDownloadListener {
                override fun parentActivity(): String = batch.activity
                override fun onAdmitted(id: String) { BatchJournal.use(context) { it.admitted(batch.id, row.id, requested.attemptId, id) } }
                override fun onSuccess(file: File) {
                    runCatching { BatchJournal.sync(context) { DownloadService.currentEntries(context) } }
                    BatchJournal.forget(row.id); message.value = "Transfer finished; checking durable receipt"
                }
                override fun onFailure(e: Throwable) {
                    kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                        runCatching { BatchJournal.use(context) { it.admissionFailed(batch.id, row.id, requested.attemptId) }; BatchJournal.sync(context) { DownloadService.currentEntries(context) } }
                        message.value = "One transfer failed or was cancelled; other items are retained"
                    }
                }
            }
            try { DownloadService.start(activity, task, listener) }
            catch (e: Exception) { withContext(Dispatchers.IO) { BatchJournal.use(context) { it.admissionFailed(batch.id, row.id, requested.attemptId) } }; throw e }
        }

        internal val dispatching = MutableStateFlow(false)
        private var dispatchJob: kotlinx.coroutines.Job? = null
        internal fun queuePlanned(activity: Context, batch: InstallBatch) {
            if (dispatchJob?.isActive == true) return
            dispatchJob = viewModelScope.launch {
                dispatching.value = true
                try {
                    for (row in batch.items) {
                        val current = withContext(Dispatchers.IO) { BatchJournal.use(context) { it.item(batch.id, row.id) } }
                        if (current.state != BatchItemState.PLANNED || BatchJournal.source(row.id) == null) continue
                        try {
                            launchOne(activity, batch, current, null)
                            batches.first { entries -> entries.singleOrNull { it.id == batch.id }?.items?.singleOrNull { it.id == row.id }?.state !in setOf(BatchItemState.REQUESTING, BatchItemState.DOWNLOADING) }
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (_: Exception) { message.value = "One item could not be queued; remaining items are retained" }
                    }
                } finally { dispatching.value = false }
            }
        }
        internal fun stopDispatching() { dispatchJob?.cancel() }

        internal fun cancel(batch: InstallBatch, row: BatchItem) = perform {
            val current = withContext(Dispatchers.IO) { BatchJournal.use(context) { it.item(batch.id, row.id) } }
            if (current.state == BatchItemState.DOWNLOADING) DownloadService.cancelEntry(context, current.transferId)
            else withContext(Dispatchers.IO) { BatchJournal.use(context) { it.cancel(batch.id, row.id) } }
            BatchJournal.forget(row.id)
        }

        internal fun review(activity: Context, batch: InstallBatch, row: BatchItem) = perform {
            // The exported installer must still stage, bind and explicitly approve the exact bytes.
            val prefs = userPreferencesRepository.data.first()
            val target = withContext(Dispatchers.IO) {
                val current = BatchJournal.use(context) { it.item(batch.id, row.id) }
                require(current.state in setOf(BatchItemState.DOWNLOADED, BatchItemState.REVIEW_FAILED))
                val file = ModuleZipTransfer.destination(Const.PUBLIC_DOWNLOADS, File(prefs.downloadPath), current.selection.filename)
                require(DurableDownloadQueue.identity(file.path) == current.target && ModuleDownloadPublisher.matchesPublished(context, Const.PUBLIC_DOWNLOADS, file, current.bytes, current.digest))
                file
            }
            InstallActivity.startBatch(activity, target.toUri(), batch.id, row.id)
        }

        internal fun acknowledge(batch: InstallBatch, row: BatchItem) = perform {
            val current = withContext(Dispatchers.IO) { BatchJournal.use(context) { it.item(batch.id, row.id) } }
            require(current.state in setOf(BatchItemState.INSTALL_RETURNED, BatchItemState.INSTALL_UNKNOWN))
            history.acknowledgeInstallOutcome(current.installActivity)
            withContext(Dispatchers.IO) { BatchJournal.use(context) { it.acknowledgeInstall(batch.id, row.id, current.installActivity) } }
        }

        internal fun discard(batch: InstallBatch) = perform {
            val current = withContext(Dispatchers.IO) { BatchJournal.use(context) { it.batch(batch.id) } }
            require(current.canClose)
            history.closeBatch(current.activity, current.items.any { it.installActivity.isNotEmpty() })
            withContext(Dispatchers.IO) { BatchJournal.use(context) { it.remove(batch.id) }; current.items.forEach { BatchJournal.forget(it.id) } }
            message.value = "Finished batch removed; published files and Activity history retained"
        }

        @Composable
        fun getProgress(item: VersionItem): Float {
            val progress by DownloadService
                .getProgressByKey(item.hashCode())
                .collectAsStateWithLifecycle(initialValue = 0f)

            return progress
        }
    }
