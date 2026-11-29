package com.dergoogler.mmrl.viewmodel

import android.app.Application
import android.net.Uri
import com.dergoogler.mmrl.BuildConfig
import com.dergoogler.mmrl.app.Const
import com.dergoogler.mmrl.app.Event
import com.dergoogler.mmrl.database.activity.ActivityHistoryRepository
import com.dergoogler.mmrl.datastore.UserPreferencesRepository
import com.dergoogler.mmrl.download.TransferControl
import com.dergoogler.mmrl.model.online.Blacklist
import com.dergoogler.mmrl.platform.PlatformManager
import com.dergoogler.mmrl.repository.LocalRepository
import com.dergoogler.mmrl.repository.ModulesRepository
import com.dergoogler.mmrl.review.BatchJournal
import com.dergoogler.mmrl.review.ModuleInstallReview
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.mmrlx.terminal.newSuperUserPty
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FilterInputStream
import java.time.LocalDateTime
import javax.inject.Inject

internal data class BatchInstallBinding(val batch: String, val item: String)
internal data class PendingInstallReview(val review: ModuleInstallReview, val activity: String, val batch: BatchInstallBinding?)

@HiltViewModel
class InstallViewModel @Inject constructor(
    application: Application,
    localRepository: LocalRepository,
    modulesRepository: ModulesRepository,
    userPreferencesRepository: UserPreferencesRepository,
    private val activityHistoryRepository: ActivityHistoryRepository,
) : TerminalViewModel(application, localRepository, modulesRepository, userPreferencesRepository) {
    val logfile get() = "Install_${LocalDateTime.now()}.log"

    internal suspend fun prepareReview(uri: Uri, binding: BatchInstallBinding?): PendingInstallReview {
        require(uri.scheme in setOf("content", "file")) { "Only local ZIP files can be reviewed" }
        if (uri.scheme == "file") {
            val file = File(requireNotNull(uri.path)).canonicalFile
            val root = Const.PUBLIC_DOWNLOADS.canonicalFile
            require(file.path.startsWith(root.path + File.separator)) { "File URI must be in Downloads; use the document picker elsewhere" }
        }
        var began = false
        var activity: String? = null
        var staged: ModuleInstallReview? = null
        try {
            val expected = binding?.let { b -> withContext(Dispatchers.IO + NonCancellable) {
                BatchJournal.use(context) { it.beginReview(b.batch, b.item) }.also { began = true }
            } }
            val parent = binding?.let { b -> withContext(Dispatchers.IO) { BatchJournal.use(context) { it.batch(b.batch).activity } } }
            activity = withContext(NonCancellable) { activityHistoryRepository.beginInstallReview(parent) }
            val job = currentCoroutineContext()
            withContext(Dispatchers.IO) {
                val stream = requireNotNull(context.contentResolver.openInputStream(uri)) { "ZIP cannot be opened" }
                val checked = object : FilterInputStream(stream) {
                    override fun read(): Int { job.ensureActive(); return super.read() }
                    override fun read(b: ByteArray, off: Int, len: Int): Int { job.ensureActive(); return super.read(b, off, len) }
                }
                staged = checked.use { ModuleInstallReview.stage(File(context.cacheDir.canonicalFile, "install-review-v1"), it,
                    expected?.digest, expected?.selection?.moduleId, TransferControl { job.ensureActive() }) }
            }
            val review = checkNotNull(staged)
            val preferences = userPreferencesRepository.data.first()
            require(!Blacklist.isBlacklisted(preferences.blacklistAlerts, getBlacklistById(review.metadata.id))) { "Module blocked by blacklist policy" }
            return PendingInstallReview(review, checkNotNull(activity), binding)
        } catch (failure: Throwable) {
            withContext(Dispatchers.IO + NonCancellable) {
                staged?.close()
                activity?.let { id -> runCatching { if (failure is CancellationException) activityHistoryRepository.cancelled(id) else activityHistoryRepository.failed(id, "INSTALL_FAILED") } }
                if (began && binding != null) runCatching { BatchJournal.use(context) { it.endReview(binding.batch, binding.item, failure !is CancellationException) } }
            }
            throw failure
        }
    }

    internal suspend fun cancelReview(pending: PendingInstallReview) = withContext(Dispatchers.IO + NonCancellable) {
        try { activityHistoryRepository.cancelled(pending.activity) }
        finally {
            pending.review.close()
            pending.batch?.let { BatchJournal.use(context) { journal -> journal.endReview(it.batch, it.item, false) } }
        }
    }

    /** The only path to the privileged install command. No raw URI or persisted approval is accepted. */
    internal suspend fun installReviewed(pending: PendingInstallReview, approval: ModuleInstallReview.Approval): Boolean {
        event = Event.LOADING
        var intentRecorded = false
        var dispatched = false
        var returned = false
        var shellSuccess = false
        var readbackCompleted = false
        try {
            check(platformReadyDeferred.await() && PlatformManager.isAlive) { "Root manager unavailable" }
            val preferences = userPreferencesRepository.data.first()
            val review = pending.review
            val metadata = review.metadata
            require(!Blacklist.isBlacklisted(preferences.blacklistAlerts, getBlacklistById(metadata.id))) { "Module blocked by blacklist policy" }
            val path = review.file.absolutePath
            // Root manager commands quote paths with double quotes; app-private generated path only.
            require(path.none { it in listOf('"', '$', '`', '\\') || it.isISOControl() })
            val info = withContext(Dispatchers.IO) { review.verifyUnchanged(); PlatformManager.moduleManager.getModuleInfo(path) }
            require(info != null && info.id.id == metadata.id && info.versionCode == metadata.versionCode && info.version == metadata.version) { "Manager metadata disagrees with reviewed ZIP" }
            val command = PlatformManager.moduleManager.getInstallCommand(path)
            require(!command.isNullOrBlank()) { "Root manager has no install command" }
            val env = mapOf("ASH_STANDALONE" to "1", "MMRL" to "true", "MMRL_VER" to BuildConfig.VERSION_NAME,
                "MMRL_VER_CODE" to BuildConfig.VERSION_CODE.toString(), "BULK_MODULES" to metadata.id)
            val emu = emulatorReady.await()
            log("Reviewed ${metadata.id} ${metadata.version} · SHA-256 ${review.identity.digest.hex}")
            // Persist intent before privilege. If anything fails before dispatch, explicitly record no install.
            withContext(Dispatchers.IO + NonCancellable) {
                pending.batch?.let { binding -> BatchJournal.use(context) { it.beginInstall(binding.batch, binding.item, pending.activity, review.identity.digest.hex, metadata.id) } }
                intentRecorded = true
                activityHistoryRepository.installApplying(pending.activity)
            }
            // Rehash the complete private snapshot immediately before the actual invocation.
            withContext(Dispatchers.IO) { require(review.consume(approval).absolutePath == path) }
            currentCoroutineContext().ensureActive()
            dispatched = true
            val result = emu.newSuperUserPty(command, env)
            returned = true
            shellSuccess = result.isSuccess
            if (shellSuccess) {
                // Cache only actual manager readback; shell success alone is not device acceptance.
                withContext(Dispatchers.IO) {
                    PlatformManager.moduleManager.getModuleById(info.id)?.let { localRepository.insertLocal(it) }
                }
                readbackCompleted = true
                if (preferences.deleteZipFile) log("Private reviewed copy will be removed. Original download retained to prevent deletion of unreviewed bytes.")
                log("Installer returned success. Verify device state and reboot requirements in Activity.")
            } else log("Installer returned failure. Device state needs reconciliation; no automatic rollback or retry.")
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { log(if (dispatched) "Installer outcome is uncertain; inspect Activity before any retry." else "Installation refused before dispatch. Review the original ZIP again.") }
        finally {
            withContext(Dispatchers.IO + NonCancellable) {
                try {
                    if (dispatched) activityHistoryRepository.needsReconciliation(pending.activity)
                    else activityHistoryRepository.failed(pending.activity, "INSTALL_FAILED")
                } finally {
                    try {
                        pending.batch?.let { b -> BatchJournal.use(context) { journal ->
                            if (dispatched) journal.endInstall(b.batch, b.item, returned && shellSuccess)
                            else if (intentRecorded) journal.abortBeforeDispatch(b.batch, b.item, pending.activity)
                            else journal.endReview(b.batch, b.item, true)
                        } }
                    } finally {
                        // Keep an uncertain install's owned snapshot for reconciliation; do not delete a running installer's input.
                        if (!dispatched || returned) pending.review.close()
                    }
                }
            }
            event = if (returned && shellSuccess && readbackCompleted) Event.SUCCEEDED else Event.FAILED
        }
        return returned && shellSuccess && readbackCompleted
    }
}
