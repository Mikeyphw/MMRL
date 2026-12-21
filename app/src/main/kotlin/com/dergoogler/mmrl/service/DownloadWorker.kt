package com.dergoogler.mmrl.service

import android.app.Notification
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.dergoogler.mmrl.R
import com.dergoogler.mmrl.app.Const
import com.dergoogler.mmrl.app.utils.NotificationUtils
import com.dergoogler.mmrl.github.GitHubArtifactArchivePolicy
import com.dergoogler.mmrl.github.GitHubArtifactStrategy
import com.dergoogler.mmrl.github.GitHubSourceSpec
import com.dergoogler.mmrl.github.GitHubTokenStore
import com.dergoogler.mmrl.model.ModuleIdentity
import com.dergoogler.mmrl.network.NetworkUtils
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/** A durable WorkManager request is replayed after interruption, without replaying an install. */
class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val notificationId get() = id.hashCode()
    private val progress = MutableStateFlow(-1f)

    override suspend fun doWork(): Result {
        active.add(id)
        try {
            return slots.run { transfer() }
        } finally {
            active.remove(id)
        }
    }

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private suspend fun transfer(): Result = withContext(Dispatchers.IO) {
        val identity = inputData.getString("identity") ?: return@withContext Result.failure()
        val storage = DownloadStorage(applicationContext)
        val context = kotlinx.coroutines.currentCoroutineContext()
        val checkActive = { context.ensureActive() }
        val policies = com.dergoogler.mmrl.repository.ModulePolicyStore.get(applicationContext)
        val requestedId = inputData.getString("module")
        val advertisedCode = inputData.getInt("versionCode", -1).takeIf { it >= 0 }
        fun authorizeRequest() = policies.requireAllowed(checkNotNull(requestedId) { "Missing module identity" }, advertisedCode)
        fun authorizeArchive(archive: File) {
            policies.requireArtifactAllowed(checkNotNull(requestedId), advertisedCode, GitHubArtifactArchivePolicy.moduleProperties(archive))
        }
        fun authorizePublished(uri: Uri) {
            authorizeRequest()
            // B03 receipts have no version metadata. Reopen only digest-verified bytes in private staging.
            if (policies.policy(checkNotNull(requestedId)) != null) {
                val file = File.createTempFile("policy-", ".zip", storage.directory(id))
                try {
                    checkNotNull(applicationContext.contentResolver.openInputStream(uri)).use { input ->
                        file.outputStream().use { output ->
                            val buffer = ByteArray(65536)
                            var size = 0L
                            while (true) {
                                checkActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (count == 0) continue
                                size = com.dergoogler.mmrl.network.NetworkPolicy.addReceivedBytes(size, count)
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    storage.verifyStaged(uri, file.inputStream().use { DownloadPolicy.digest(it, checkActive) })
                    authorizeArchive(file)
                } finally { file.delete() }
            }
        }
        try {
            // A previous process may have committed publication but died before WorkManager's result.
            val rawTarget = File(checkNotNull(inputData.getString("target")))
            val target = DownloadPolicy.destination(rawTarget.parentFile!!.path, rawTarget.name, Const.PUBLIC_DOWNLOADS)
            require(target.path == rawTarget.path) { "Download destination changed" }
            authorizeRequest()
            val recovered = storage.recover(id, identity, checkActive) ?: storage.reuse(identity, target, checkActive)
            if (recovered != null) { policies.withPolicyLock { authorizePublished(recovered) }; return@withContext completed(recovered) }
            val url = checkNotNull(inputData.getString("url"))
            val source = inputData.getString("source")
            val githubSpec = runCatching { GitHubSourceSpec.fromSourceUrl(source) }.getOrNull()
            val artifact = GitHubArtifactArchivePolicy.isActionsArtifactArchive(url)
            val token = if (githubSpec != null || artifact || inputData.getString("provenance")?.startsWith("mode=") == true)
                GitHubTokenStore(applicationContext).getToken() else null

            // WorkManager supports long-running work through its foreground service.
            // On platforms that deny the foreground transition, its regular job lease still
            // owns the work and can safely restart it when the lease is interrupted.
            try { setForeground(foreground(-1f)) } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: IllegalStateException) { Timber.w(error, "Foreground download not available; using scheduled worker lease") }

            val attempt = File(storage.directory(id), UUID.randomUUID().toString()).apply {
                check(mkdir()) { "Cannot create private download staging" }
            }
            val downloaded = File(attempt, "download.zip")
            val result = coroutineScope {
                val ticker = launch {
                    progress.sample(500).collect { value ->
                        setProgress(workDataOf("progress" to value))
                        notifyProgress(value)
                    }
                }
                try {
                    NetworkUtils.downloader(url, downloaded.outputStream().buffered(), { progress.value = it }, token).getOrThrow()
                    checkActive()
                    progress.value = -1f // validation / publication, not a completed transfer
                    val archive = if (artifact) GitHubArtifactArchivePolicy.materializeModuleZip(
                        downloaded, attempt, "module", forcedStrategy = githubSpec?.artifactStrategy ?: GitHubArtifactStrategy.AUTO,
                        checkActive = checkActive,
                    ).file else downloaded
                    GitHubArtifactArchivePolicy.validateModuleZip(archive, checkActive)
                    policies.withPolicyLock {
                        authorizeArchive(archive)
                        checkActive()
                        storage.publish(id, identity, archive, target, checkActive)
                    }
                } finally {
                    ticker.cancel()
                }
            }
            completed(result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.w("Module download failed: %s", error.javaClass.simpleName)
            val published = runCatching { storage.recover(id, identity, checkActive)?.also { uri -> policies.withPolicyLock { authorizePublished(uri) } } }.getOrNull()
            if (published != null) completed(published)
            else if (DownloadPolicy.retry(error, runAttemptCount)) Result.retry()
            else {
                val message = when (error) {
                    is com.dergoogler.mmrl.network.NetworkHttpException -> "HTTP ${error.statusCode}"
                    is java.io.IOException -> "Download I/O failure"
                    else -> (error.message ?: "Download failed").take(500)
                }
                runCatching { NotificationManagerCompat.from(applicationContext).notify(notificationId xor 0x40000000,
                    notification(-1f, message, false)) }
                Result.failure(workDataOf("error" to message))
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                NotificationManagerCompat.from(applicationContext).cancel(notificationId)
                runCatching { storage.cleanup(id, identity) }
                    .onFailure { Timber.w(it, "Download cleanup deferred to reconciliation") }
            }
        }
    }

    private fun completed(uri: Uri): Result {
        runCatching { NotificationManagerCompat.from(applicationContext).notify(notificationId xor 0x40000000,
            notification(1f, applicationContext.getString(R.string.message_download_success), false, uri)) }
        return Result.success(workDataOf("uri" to uri.toString()))
    }

    private fun notification(value: Float, message: String? = null, ongoing: Boolean = true, uri: Uri? = null): Notification {
        val builder = NotificationCompat.Builder(applicationContext, NotificationUtils.CHANNEL_ID_DOWNLOAD)
            .setSmallIcon(R.drawable.launcher_outline)
            .setContentTitle(inputData.getString("title") ?: applicationContext.getString(R.string.notification_name_download))
            .setContentText(message ?: inputData.getString("description"))
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
        if (ongoing) builder.setProgress(100, (value.coerceIn(0f, 1f) * 100).toInt(), value < 0)
            .addAction(0, applicationContext.getString(R.string.dialog_cancel), WorkManager.getInstance(applicationContext).createCancelPendingIntent(id))
        if (uri != null) {
            val intent = android.content.Intent(applicationContext, com.dergoogler.mmrl.ui.activity.terminal.install.InstallActivity::class.java)
                .setData(uri).putExtra("confirm", true)
            builder.setContentIntent(android.app.PendingIntent.getActivity(applicationContext, notificationId, intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)).setAutoCancel(true)
        }
        return builder.build()
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun notifyProgress(value: Float) {
        runCatching { NotificationManagerCompat.from(applicationContext).notify(notificationId, notification(value)) }
    }

    private fun foreground(value: Float): ForegroundInfo =
        if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(notificationId, notification(value), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(notificationId, notification(value))

    companion object {
        const val TAG = "mmrl-module-download"
        private val slots = DownloadSlots()
        internal val active = ConcurrentHashMap.newKeySet<UUID>()
    }
}
